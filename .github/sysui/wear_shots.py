#!/usr/bin/env python3
"""Screenshots of the watch's system UI, each state the simulator draws, driven over its control
channel as an agent drives it: samples/wearsysui (a tile, Glance Wear widgets, notifications) on a
watch with `--launcher`.

    wear_shots.py --cli <android-simulator> --apk <wearsysui.apk> [--java <JDK 21>] [--out DIR]
                  [--faketime "2026-06-01 09:30:00"]

Writes `<state>.png` per state and an `index.json` naming them, in the order taken (the format
.github/web-preview/web_preview.py merges and compares). `--faketime` is sysui_shots.py's.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
sys.path.insert(0, str(Path(__file__).resolve().parent))
from simulator_smoke import Simulator  # noqa: E402
from sysui_shots import faketime_env  # noqa: E402

PKG = "ee.schimke.composeai.samples.wearsysui"
SETTLE_S = 2.0


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--cli", required=True)
    ap.add_argument("--apk", required=True)
    ap.add_argument("--java")
    ap.add_argument("--sdk", default="36")
    ap.add_argument("--out", default="build/wear-shots")
    ap.add_argument("--only", help="comma-separated states to take")
    ap.add_argument("--faketime", help="the wall time to stop the simulator's clock at")
    args = ap.parse_args()
    out = Path(args.out).absolute()
    out.mkdir(parents=True, exist_ok=True)
    for old in out.glob("*.png"):
        old.unlink()

    subcommand = [] if Path(args.cli).name == "android-simulator" else ["android-simulator"]
    command = [args.cli, *subcommand, args.apk, "--headless", "--control", "stdio",
               "--launcher", "--sdk", args.sdk]
    if args.java:
        command += ["--java", args.java]
    env = dict(os.environ)
    if args.faketime:
        env.update(faketime_env(args.faketime))
    sim = Simulator(command, out / "simulator.stderr.log", env)
    shots: list[dict] = []
    only = set(args.only.split(",")) if args.only else None

    def shot(state_id: str, title: str) -> None:
        if only and state_id not in only:
            return
        time.sleep(SETTLE_S)
        sim.command("screenshot", path=str(out / f"{state_id}.png"))
        shots.append({"id": state_id, "title": title})
        print(f"shot {state_id}", flush=True)

    try:
        sim.wait_for(lambda o: o.get("event") == "ready", 300, "ready")
        sim.command("permissions", package=PKG, grant=["android.permission.POST_NOTIFICATIONS"])
        sim.command("startActivity", intent={"component": f"{PKG}/.MainActivity"})
        shot("wear-app", "Wear: an app")

        sim.command("home")
        shot("wear-watchface", "Wear: the watch face")

        sim.command("quickSettings")
        shot("wear-quick-settings", "Wear: quick settings")
        sim.command("home")

        sim.command("notifications", op="open")
        shot("wear-notifications", "Wear: the notification stream")
        sim.command("home")

        sim.command("launcher")
        shot("wear-launcher", "Wear: the app launcher")
        sim.command("home")

        # A watch app's widgets are on the carousel from the start; its tile is on the add page.
        pages = sim.command("tiles", op="list")["pages"]
        sim.command("tiles", op="show", index=pages.index("add"))
        shot("wear-tiles-add", "Wear: the carousel's add page")
        sim.command("tiles", op="show", index=pages.index("widgets"))
        shot("wear-widgets", "Wear: the app's widgets, large and small")
        sim.command("tiles", op="layout", value="tiles")
        sim.command("tiles", op="show", component=f"{PKG}/.NextTaskWidget")
        shot("wear-widget-tile", "Wear: a widget as a compatibility tile")
        # What a renderer updated from the Play Store lists: core text, for one.
        sim.command("tiles", op="renderer", value="latest")
        shot("wear-widget-tile-latest", "Wear: a compatibility tile, latest renderer")
        # The same widget as Wear OS 7 shows one that declares a large container.
        sim.command("tiles", op="renderer", value="base")
        sim.command("tiles", op="layout", value="pages")
        sim.command("tiles", op="show", component=f"{PKG}/.NextTaskWidget")
        shot("wear-widget-page", "Wear: a large widget on its own page")
        sim.command("tiles", op="show", component=f"{PKG}/.ProgressWidget")
        shot("wear-widget-page-small", "Wear: a small widget on its own page")
        sim.command("tiles", op="renderer", value="latest")
        sim.command("tiles", op="layout", value="list")
        pages = sim.command("tiles", op="list")["pages"]
        sim.command("tiles", op="show", index=pages.index("widgets"))
        shot("wear-widgets-latest", "Wear: the app's widgets, latest renderer")
        sim.command("tiles", op="renderer", value="base")
        sim.command("tiles", op="add", component=f"{PKG}/.TasksTile")
        sim.command("tiles", op="show", component=f"{PKG}/.TasksTile")
        shot("wear-tile", "Wear: the app's tile")
    finally:
        (out / "index.json").write_text(json.dumps(shots, indent=2) + "\n")
        code = sim.close()
        print(f"simulator exited {code}; {len(shots)} shots in {out}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
