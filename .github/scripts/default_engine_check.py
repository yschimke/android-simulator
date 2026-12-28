#!/usr/bin/env python3
"""What a launch that names no engine runs on, and what a client then does to the app.

    default_engine_check.py --cli CLI --desktop APK --adaptive APK --gl APK

On Linux that is apksim: the app's life cycle, the screen's power, a page and a share it leaves for, and the fold, on
the real engine, and a GLSurfaceView (it needs the host's libEGL). A launch and a scenario that apksim cannot run go to
Robolectric and say so. With a display (or xvfb-run) the app starts in a desktop window too.
"""

import argparse
import os
import sys
import tempfile
from concurrent.futures import ThreadPoolExecutor

ROOT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(ROOT, "clients", "python"))

from android_simulator import Simulator, SimulatorError  # noqa: E402

LINK = "https://example.com/"


def refused(sim, command, *words, **args):
    try:
        got = sim.cmd(command, **args)
    except SimulatorError as e:
        assert all(w in str(e) for w in words), f"{command}: {e}"
    else:
        raise AssertionError(f"{command} {args} was not refused: {got}")


def activities(sim):
    return [a["activity"].rsplit(".", 1)[-1] for a in sim.cmd("activities")["activities"]]


def life(cli, apk, log):
    with Simulator([apk], cli=[cli], args=["--headless"], log=log) as sim:
        assert sim.info()["backend"] == "aglose", sim.info()
        declared = sim.cmd("components")
        assert declared["launcher"] in declared["activities"], declared

        assert sim.cmd("sleep")["interactive"] is False
        assert "activity" not in sim.info(), "the app is still in front of a dark screen"
        assert sim.cmd("wake")["state"] == "on"
        assert activities(sim) == ["MainActivity"]
        state = sim.cmd("savedState")
        assert state["bytes"] > 0 and state["bundle"], state

        sim.tap("Open website")
        (page,) = sim.cmd("browser")["pending"]
        assert page["url"] == LINK, page
        refused(sim, "browser", "no activity", url="nobody://here")
        assert sim.cmd("browser", cancel=True)["answer"] == "closed"
        assert sim.cmd("browser")["pending"] == []

        sim.tap("Share text")
        assert sim.cmd("share")["sheet"] is not None
        refused(sim, "share", "lists no nobody", answer="nobody")
        assert sim.cmd("share", answer="dismiss")["sheet"] is None

        saved = sim.cmd("credentials", save={"id": "ada lovelace", "password": "p w%+"})
        assert saved["passwords"] == ["ada lovelace"], saved
        assert sim.cmd("credentials", forget=True)["passwords"] == []

        refused(sim, "pcap", "--backend robolectric")
        refused(sim, "stopService", "no service", component=".Nope")
        assert sim.cmd("forceStop")["activities"], "nothing was stopped"
        assert activities(sim) == []
        sim.cmd("startActivity", component=declared["launcher"])
        assert activities(sim) == ["MainActivity"]
        assert sim.cmd("finish")["top"] is None


def fold(cli, apk, log):
    with Simulator([apk], cli=[cli], args=["--headless", "--device", "foldable"], log=log) as sim:
        assert sim.cmd("posture", value="book")["orientation"] == "vertical"
        refused(sim, "posture", "rotate", value="tabletop")
        sim.cmd("rotate", value="landscape")
        assert sim.cmd("posture", value="tabletop")["orientation"] == "horizontal"
        sim.cmd("posture", value="flat")


def gl(cli, apk, log):
    """OpenGL ES from Java alone: the sample says on the screen what draws it."""
    with Simulator([apk], cli=[cli], args=["--headless"], log=log) as sim:
        assert sim.info()["backend"] == "aglose", sim.info()
        sim.wait_for("OpenGL ES", timeout=30)


def window(cli, apk, log):
    """The app in a desktop window, which needs a display."""
    with Simulator([apk], cli=[cli], args=["--desktop", "--no-profile", "--no-sandbox"], log=log) as sim:
        assert sim.info()["backend"] == "aglose", sim.info()
        assert sim.cmd("desktop")["framesPainted"] > 0


def robolectric(cli, apk, log):
    """An API level that apksim does not have."""
    with Simulator([apk], cli=[cli], args=["--headless", "--sdk", "36"], log=log) as sim:
        assert "backend" not in sim.info(), sim.info()
    with open(log) as f:
        assert "runs on Robolectric, not apksim: apksim runs API 37" in f.read()


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--cli", required=True)
    parser.add_argument("--desktop", required=True, help="samples/desktop's APK")
    parser.add_argument("--adaptive", required=True, help="samples/adaptive's APK")
    parser.add_argument("--gl", required=True, help="samples/gl's APK")
    parser.add_argument("--logs", default=tempfile.mkdtemp(prefix="default-engine-"))
    args = parser.parse_args()
    os.makedirs(args.logs, exist_ok=True)
    checks = {life: args.desktop, fold: args.adaptive, gl: args.gl, robolectric: args.desktop}
    if os.environ.get("DISPLAY"):
        checks[window] = args.desktop
    failed = 0
    with ThreadPoolExecutor(2) as pool:
        runs = {
            check.__name__: pool.submit(check, args.cli, apk, os.path.join(args.logs, f"{check.__name__}.log"))
            for check, apk in checks.items()
        }
        for name, run in runs.items():
            error = run.exception()
            failed += error is not None
            print(f"{'FAIL' if error else 'ok  '} {name}{f': {error!r}' if error else ''}", flush=True)
    if failed:
        sys.exit(f"default engine: {failed} of {len(runs)} failed; logs in {args.logs}")


if __name__ == "__main__":
    main()
