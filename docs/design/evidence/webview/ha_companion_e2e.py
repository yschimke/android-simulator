"""Home Assistant Companion (home-assistant/android, minimal flavor) in the simulator against a real
Home Assistant: onboarding in its WebView, sign-in on HA's own login page, the external bus
(`externalApp`, V1) authenticating, and the dashboard. Plan T10's end-to-end check.

    python3 ha_companion_e2e.py <app-minimal-debug.apk> <out-dir> [--port 8133]

Needs Docker, a Chromium (COMPOSE_PREVIEW_CHROMIUM), SIM_CLI pointing at a build of the simulator's
CLI, and homeassistant-remotecompose's `simulator/ha_instance.py` on HA_INSTANCE_DIR (the pinned HA
image, its owner `restore` onboarded). The instance gets `mobile_app`, which the app registers with,
and three local helpers for its dashboard; its last onboarding step (`integration`) is completed as
the owner. Home Assistant itself is unchanged.
"""
from __future__ import annotations

import argparse
import json
import os
import subprocess
import sys
import tempfile
import time
import urllib.request

sys.path.insert(0, os.path.join(os.path.dirname(__file__), "../../../../clients/python"))
from android_simulator import Simulator  # noqa: E402

CONFIG = """homeassistant:
  name: Restore test
  unit_system: metric
  time_zone: UTC
  country: GB
  currency: GBP
frontend:
mobile_app:
input_boolean:
  porch_light:
    name: Porch light
  away_mode:
    name: Away mode
input_number:
  thermostat:
    name: Thermostat
    min: 10
    max: 30
    step: 0.5
"""


def start_home_assistant(port: int):
    sys.path.insert(0, os.environ.get("HA_INSTANCE_DIR", "/home/user/homeassistant-remotecompose/simulator"))
    from ha_instance import OWNER, HomeAssistant

    ha = HomeAssistant(name=f"t10-webview-ha-{port}", port=port)
    ha.start()
    with tempfile.NamedTemporaryFile("w", suffix=".yaml", delete=False) as f:
        f.write(CONFIG)
    subprocess.run(["docker", "cp", f.name, f"{ha.name}:/config/configuration.yaml"], check=True)
    # Home Assistant saves its auth store a few seconds after onboarding creates the owner. A
    # restart before that, or one that kills it mid-shutdown (Docker's default 10 s), loses the
    # owner: the login then finds `restore`'s credentials with no user and makes a new one, an
    # admin that is not the owner (the frontend's `restore`, `is_owner: false`).
    wait_owner_saved(ha)
    subprocess.run(["docker", "restart", "-t", "60", ha.name], check=True, capture_output=True)
    ha._wait(240)
    client_id = f"{ha.url}/"
    flow = ha.post_json("/auth/login_flow", {"client_id": client_id, "handler": ["homeassistant", None],
                                              "redirect_uri": client_id})
    step = ha.post_json(f"/auth/login_flow/{flow['flow_id']}",
                        {"client_id": client_id, "username": OWNER[0], "password": OWNER[1]})
    token = ha.post_form("/auth/token", {"client_id": client_id, "code": step["result"],
                                         "grant_type": "authorization_code"})["access_token"]
    ha.post_json("/api/onboarding/integration", {"client_id": client_id, "redirect_uri": client_id},
                 bearer=token)
    with urllib.request.urlopen(f"{ha.url}/api/onboarding") as r:
        assert all(s["done"] for s in json.load(r)), "onboarding is not complete"
    return ha, OWNER


def wait_owner_saved(ha, timeout: float = 60) -> None:
    """Waits until Home Assistant's saved auth store holds the onboarded owner."""
    deadline = time.time() + timeout
    while time.time() < deadline:
        done = subprocess.run(["docker", "exec", ha.name, "cat", "/config/.storage/auth"],
                              capture_output=True, text=True)
        if done.returncode == 0 and any(
            user["is_owner"] for user in json.loads(done.stdout)["data"]["users"]
        ):
            return
        time.sleep(1)
    raise RuntimeError("Home Assistant never saved its owner to its auth store")


def webview(sim: Simulator, op: str, contains: str = "", timeout: float = 90):
    return sim.wait_event(
        lambda e: e.get("event") == "webview" and e.get("op") == op and contains in json.dumps(e),
        timeout=timeout,
    )


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("apk")
    parser.add_argument("out")
    parser.add_argument("--port", type=int, default=8133)
    args = parser.parse_args()
    os.makedirs(args.out, exist_ok=True)
    ha, (username, password) = start_home_assistant(args.port)
    server = f"http://10.0.2.2:{args.port}"
    shot = lambda name: sim.screenshot(os.path.join(args.out, name))  # noqa: E731
    try:
        with Simulator([args.apk], log=os.path.join(args.out, "simulator.log")) as sim:
            sim.tap("Connect to my Home Assistant server")
            sim.tap("Enter address manually")
            sim.cmd("text", text=server)
            sim.tap("Connect")
            # Onboarding's WebView: HA's own login page.
            webview(sim, "loaded", "/auth/authorize")
            sim.wait_for("Log in", timeout=60)
            shot("1-login.png")
            sim.cmd("tap", resourceId="username")
            sim.cmd("text", text=username)
            sim.cmd("tap", resourceId="password")
            sim.cmd("text", text=password)
            sim.tap("Log in")
            # The page's redirect to the app's scheme reached shouldOverrideUrlLoading.
            callback = webview(sim, "override", "homeassistant://auth-callback")
            assert callback["overridden"], callback
            sim.wait_for("Save", timeout=60)
            sim.tap("Save")
            sim.wait_for("Got it", timeout=60)
            sim.cmd("swipe", x1=270, y1=800, x2=270, y2=200, durationMs=300)
            sim.tap("Got it")
            sim.wait_for("Most secure: Allow this app to know when you're home", timeout=60)
            sim.cmd("swipe", x1=270, y1=800, x2=270, y2=200, durationMs=300)
            sim.tap("Less secure: Do not allow this app to know when you're home")
            sim.tap("Next")
            # The frontend: its external bus asks the app for a token, and the dashboard loads.
            auth = webview(sim, "bridge", '"method": "getExternalAuth"', timeout=120)
            assert auth["interface"] == "externalApp", auth
            webview(sim, "bridge", '"method": "externalBus"', timeout=120)
            webview(sim, "title", "Overview", timeout=120)
            time.sleep(3)
            if "Close sheet" in sim.texts():
                shot("2-notifications.png")
                sim.tap("Close sheet")
            # The frontend's connection is the owner's, with the token the app gave it (its user
            # is a placeholder until auth/current_user answers).
            deadline = time.time() + 60
            while True:
                user = sim.cmd(
                    "webview",
                    eval="(({user, connected, states}) => ({name: user.name, owner: user.is_owner,"
                    " connected, entities: Object.keys(states).length}))"
                    "(document.querySelector('home-assistant').hass)",
                )
                signed_in = json.loads(user["result"])
                if signed_in["owner"] is True or time.time() > deadline:
                    break
                time.sleep(1)
            if signed_in["owner"] is not True:
                shot("3-dashboard-failed.png")
            assert signed_in["owner"] is True, user
            time.sleep(2)
            shot("3-dashboard.png")
            print(json.dumps({"ok": True, "user": signed_in, "url": user["url"]}))
    finally:
        ha.stop()


if __name__ == "__main__":
    main()
