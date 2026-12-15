#!/usr/bin/env python3
"""End-to-end check of an experimental apksim device in a Wear pairing.

Launches the datalayer sample pair with one device (`--apksim watch`, the default, or `phone`) on
the Android CLI's `android apksim`
(`--backend <device>=apksim --experimental`) and the other in the Robolectric simulator, both on the
launch's real DataLayerHub, then on the control channel taps the phone's button twice and waits for
the watch to show the phone's message (`Watch got hi <n>`) and data item (`Data: count <n>`).

    ./gradlew :simulator-cli:installDist :samples:datalayer-phone:assembleDebug \\
        :samples:datalayer-watch:assembleDebug
    ANDROID_CLI_APKSIM=1 python3 scripts/apksim_pair_e2e.py [--out DIR]

Needs Java 21 for the simulator, and `android` (the Android CLI) on PATH with apksim's pack. Exits 0
when both arrive; prints each step. `--out` keeps both devices' screenshots.
"""
import argparse
import json
import os
import queue
import subprocess
import sys
import threading
import time

ROOT = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
CLI = os.path.join(ROOT, "simulator/cli/build/install/android-simulator/bin/android-simulator")
PHONE = os.path.join(ROOT, "samples/datalayer/phone/build/outputs/apk/debug/datalayer-phone-debug.apk")
WATCH = os.path.join(ROOT, "samples/datalayer/watch/build/outputs/apk/debug/datalayer-watch-debug.apk")


class Session:
    """A `--control stdio` launch: requests by id, events and replies read on a thread."""

    def __init__(self, args):
        self.proc = subprocess.Popen(
            args, stdin=subprocess.PIPE, stdout=subprocess.PIPE, stderr=sys.stderr, text=True
        )
        self.lines = queue.Queue()
        self.next_id = 0
        threading.Thread(target=self._read, daemon=True).start()

    def _read(self):
        for line in self.proc.stdout:
            try:
                self.lines.put(json.loads(line))
            except ValueError:
                pass
        self.lines.put(None)

    def wait_for(self, match, timeout):
        deadline = time.time() + timeout
        while time.time() < deadline:
            try:
                message = self.lines.get(timeout=max(0.1, deadline - time.time()))
            except queue.Empty:
                break
            if message is None:
                raise RuntimeError("the launch ended")
            if match(message):
                return message
        raise TimeoutError("timed out")

    def call(self, device, cmd, timeout=60, **fields):
        self.next_id += 1
        request = dict(id=self.next_id, device=device, cmd=cmd, **fields)
        self.proc.stdin.write(json.dumps(request) + "\n")
        self.proc.stdin.flush()
        reply = self.wait_for(lambda m: m.get("id") == request["id"], timeout)
        if not reply.get("ok"):
            raise RuntimeError(f"{device} {cmd}: {reply.get('error')}")
        return reply.get("result", {})

    def texts(self, device):
        """Every text on [device]'s screen, from its view hierarchy (nested or flat)."""
        found = []

        def walk(value):
            if isinstance(value, dict):
                if isinstance(value.get("text"), str) and value["text"]:
                    found.append(value["text"])
                for child in value.values():
                    walk(child)
            elif isinstance(value, list):
                for child in value:
                    walk(child)

        walk(self.call(device, "hierarchy", flat=True))
        return list(dict.fromkeys(found))

    def close(self):
        try:
            self.proc.stdin.write(json.dumps({"id": 0, "cmd": "quit"}) + "\n")
            self.proc.stdin.flush()
            self.proc.wait(timeout=30)
        except (OSError, subprocess.TimeoutExpired):
            self.proc.kill()


def main():
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--apksim", choices=["watch", "phone"], default="watch",
                        help="the device on apksim: watch (default; a Robolectric phone pairs it) or "
                        "phone (a Robolectric watch, the launch's first device, pairs it)")
    parser.add_argument("--out", help="directory for both devices' screenshots")
    parser.add_argument("--timeout", type=int, default=240, help="seconds to wait for each step")
    a = parser.parse_args()
    for path in (CLI, PHONE, WATCH):
        if not os.path.exists(path):
            sys.exit(f"missing {path}: build it first (see --help)")
    # The launch's first device runs in the simulator: the Robolectric one leads.
    if a.apksim == "watch":
        devices = [PHONE, "--pair", WATCH]
    else:
        devices = [WATCH, "--app", f"phone:{PHONE}"]
    session = Session([CLI, *devices, "--backend", f"{a.apksim}=apksim", "--experimental",
                       "--control", "stdio"])
    try:
        ready = set()

        def both_ready(m):
            if m.get("event") == "ready":
                ready.add(m.get("device"))
            return len(ready) >= 2

        session.wait_for(both_ready, a.timeout)
        print(f"ready: {sorted(ready)}", flush=True)
        for _ in range(2):
            # By class: Robolectric reports the button's rendered "TAP ME", apksim its "Tap me".
            session.call("phone", "tap", cls="android.widget.Button")
            time.sleep(1)
        deadline = time.time() + a.timeout
        while True:
            watch = session.texts("watch")
            got = any(t.startswith("Watch got hi") for t in watch)
            data = any(t.startswith("Data: count") for t in watch)
            if (got and data) or time.time() > deadline:
                break
            time.sleep(1)
        phone = session.texts("phone")
        print(f"phone: {phone}", flush=True)
        print(f"watch: {watch}", flush=True)
        if a.out:
            os.makedirs(a.out, exist_ok=True)
            for device in ("phone", "watch"):
                path = os.path.abspath(os.path.join(a.out, f"{device}.png"))
                session.call(device, "screenshot", path=path)
                print(f"screenshot: {path}", flush=True)
        print("message: " + ("ok" if got else "MISSING"))
        print("data item: " + ("ok" if data else "MISSING"))
        return 0 if got and data else 1
    finally:
        session.close()


if __name__ == "__main__":
    sys.exit(main())
