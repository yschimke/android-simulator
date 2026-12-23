#!/usr/bin/env python3
"""Screenshots of the phone's system UI, each state the simulator draws, driven over its control
channel as an agent drives it: samples/sysui (widgets, shortcuts, notifications of each style) on a
phone with `--launcher`.

    sysui_shots.py --cli <android-simulator> --apk <sysui.apk> [--java <JDK 21>] [--out DIR]
                   [--faketime "2026-06-01 09:30:00"]

`--faketime` stops the simulator's wall clock at that time (libfaketime, monotonic time left alone),
so the status bar's clock, the date and notification times draw the same on every run.

Writes `<state>.png` per state and an `index.json` naming them, in the order taken (the format
.github/web-preview/web_preview.py merges and compares).
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from simulator_smoke import Simulator  # noqa: E402

PKG = "ee.schimke.composeai.samples.sysui"
SETTLE_S = 1.5
# A heads-up card shows for five seconds of the simulator's uptime (PhoneSystemUi.HEADS_UP_MS).
HEADS_UP_TIMEOUT_S = 15


def faketime_env(at: str) -> dict[str, str]:
    """The environment that preloads libfaketime into the simulator (not this script, whose sleeps
    a stopped clock would break), its wall clock stopped at [at]."""
    candidates = [
        Path("/usr/lib/x86_64-linux-gnu/faketime/libfaketime.so.1"),
        Path("/usr/lib/aarch64-linux-gnu/faketime/libfaketime.so.1"),
        Path("/usr/lib/faketime/libfaketime.so.1"),
    ]
    lib = next((c for c in candidates if c.exists()), None)
    if lib is None:
        raise SystemExit("--faketime needs libfaketime (apt-get install faketime)")
    return {
        "LD_PRELOAD": str(lib),
        "FAKETIME": at,
        "FAKETIME_DONT_FAKE_MONOTONIC": "1",
        "FAKETIME_NO_CACHE": "1",
    }


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--cli", required=True)
    ap.add_argument("--apk", required=True)
    ap.add_argument("--java")
    ap.add_argument("--sdk", default="36")
    ap.add_argument("--out", default="build/sysui-shots")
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
    shots: list[dict] = []
    only = set(args.only.split(",")) if args.only else None
    try:
        app_drawn_bar(Simulator(command, out / "simulator.stderr.log", env), out, shots, only)
        if not only or any(s.startswith("sysui-host-bar") for s in only):
            host_drawn_bar(
                Simulator([*command, "--host-status-bar"], out / "simulator-host-bar.stderr.log", env),
                out, shots, only)
    finally:
        (out / "index.json").write_text(json.dumps(shots, indent=2) + "\n")
        print(f"{len(shots)} shots in {out}")
    return 0


def shooter(sim: Simulator, out: Path, shots: list[dict], only: set[str] | None):
    """Takes a state's screenshot, unless [only] leaves it out."""

    def shot(state_id: str, title: str) -> None:
        if only and state_id not in only:
            return
        time.sleep(SETTLE_S)
        sim.command("screenshot", path=str(out / f"{state_id}.png"))
        shots.append({"id": state_id, "title": title})
        print(f"shot {state_id}", flush=True)
    return shot


def heads_up_gone(sim: Simulator) -> None:
    """Waits for the heads-up card to time out. Whether it is still up when a shot is taken would
    otherwise depend on how long the steps before it took on that machine."""
    deadline = time.monotonic() + HEADS_UP_TIMEOUT_S
    while sim.command("statusBar").get("headsUp") is not None:
        if time.monotonic() > deadline:
            raise SystemExit(f"the heads-up card was still up after {HEADS_UP_TIMEOUT_S}s")
        time.sleep(0.25)


def app_drawn_bar(sim: Simulator, out: Path, shots: list[dict], only: set[str] | None) -> None:
    """Every system UI state, the status bar drawn by the app's simulator."""
    shot = shooter(sim, out, shots, only)
    try:
        sim.wait_for(lambda o: o.get("event") == "ready", 300, "ready")
        # As a person allowing the app's notifications: then it posts them, opened again.
        sim.command("permissions", package=PKG, grant=["android.permission.POST_NOTIFICATIONS"])
        sim.command("startActivity", intent={"component": f"{PKG}/.MainActivity"})
        # Its notifications in the bar, once the heads-up card of the first has gone.
        heads_up_gone(sim)
        shot("sysui-app", "System UI: an app, its notifications in the status bar")

        # The app shares its list: the share sheet over it, then the app's own target picked.
        sim.command("startActivity", intent={
            "component": f"{PKG}/.MainActivity",
            "extras": {"share": {"type": "boolean", "value": True}}})
        # The share sheet alone: the heads-up card of the notifications just posted has gone.
        heads_up_gone(sim)
        shot("sysui-share-sheet", "System UI: the share sheet")
        sim.command("share", answer="Add to Tasks")
        shot("sysui-share-picked", "System UI: the app's own share target, picked")
        sim.command("back")

        sim.command("notifications", op="open")
        shot("sysui-shade", "System UI: the notification shade")
        sim.command("notification", op="expand", key=2)
        shot("sysui-shade-expanded", "System UI: the shade, a notification expanded")
        sim.command("notifications", op="close")

        sim.command("quickSettings")
        shot("sysui-quick-settings", "System UI: quick settings")
        sim.command("notifications", op="close")

        sim.command("keyboard", op="show")
        shot("sysui-keyboard", "System UI: the on-screen keyboard")
        sim.command("keyboard", op="hide")

        # Developer options' Pointer location: the last gesture's trail, crosshairs and the
        # strip of coordinates along the top.
        sim.command("settings", op="put", namespace="system", key="pointer_location", value=1)
        sim.command("swipe", x1=120, y1=760, x2=420, y2=560, durationMs=300)
        shot("sysui-pointer-location", "System UI: Pointer location after a swipe")
        sim.command("settings", op="put", namespace="system", key="pointer_location", value=0)

        # Show taps: a disc under a finger held down (one that lifted fades after a second).
        sim.command("settings", op="put", namespace="system", key="show_touches", value=1)
        sim.command("touch", action="down", x=270, y=640)
        shot("sysui-show-taps", "System UI: Show taps, a finger held down")
        sim.command("touch", action="up", x=270, y=640)
        sim.command("settings", op="put", namespace="system", key="show_touches", value=0)

        sim.command("home")
        shot("sysui-home", "System UI: the home screen")
        for provider in ("TodayWidget", "ProgressWidget", "ListWidget"):
            sim.command("widget", action="add", provider=f"{PKG}.{provider}")
        shot("sysui-home-widgets", "System UI: the home screen with the app's widgets")

        # The Widgets control panel, as a person uses it: choose a placed widget, open its settings.
        time.sleep(SETTLE_S)  # The panel follows the home screen within a few cycles.
        sim.command("controls", op="set", panel="widgets", key="placed", value="Today")
        time.sleep(SETTLE_S)
        sim.command("controls", op="set", panel="widgets", key="configure", value=True)
        shot("sysui-widget-settings", "System UI: a widget's settings, opened from the Widgets panel")
        sim.command("back")

        sim.command("picker", action="open")
        shot("sysui-widget-picker", "System UI: the widget picker")
        sim.command("picker", action="close")

        sim.command("shortcuts", action="open")
        shot("sysui-shortcuts", "System UI: an app icon's shortcuts")
        sim.command("home")

        sim.command("drawer", action="open")
        shot("sysui-drawer", "System UI: the app drawer")
        sim.command("drawer", action="close")

        sim.command("notifications", op="open")
        shot("sysui-home-shade", "System UI: the shade over the home screen")
        sim.command("notifications", op="close")

        sim.command("lockScreen", op="lock")
        shot("sysui-lock-screen", "System UI: the lock screen")
        sim.command("lockScreen", op="unlock")

        # The emulator's cutout overlays: the bar grows to the cutout and its clock moves past it.
        # Over the home screen, after every other home state: a turn re-flows the home grid, and an
        # icon keeps the cell it moved to.
        sim.command("display", cutout="punch-hole")
        shot("sysui-cutout-punch-hole", "System UI: the status bar around a punch-hole cutout")
        sim.command("display", cutout="tall")
        sim.command("rotate", value="landscape")
        shot("sysui-cutout-tall-landscape", "System UI: a tall cutout, turned to landscape")
        sim.command("rotate", value="portrait")
        sim.command("display", cutout="none")

        # The share sheet turned, after every home state for the same reason: the apps outgrow
        # the rows the sheet gives them, the grid scrolls, and the preview and Copy stay put.
        sim.command("startActivity", intent={
            "component": f"{PKG}/.MainActivity",
            "extras": {"share": {"type": "boolean", "value": True}}})
        sim.command("rotate", value="landscape")
        shot("sysui-share-sheet-landscape", "System UI: the share sheet in landscape, its apps capped")
        sim.command("swipe", x1=480, y1=480, x2=480, y2=200, durationMs=400)
        shot("sysui-share-sheet-scrolled", "System UI: the share sheet in landscape, scrolled to its last apps")
        sim.command("share", answer="dismiss")
        sim.command("rotate", value="portrait")

        sim.command("startActivity", intent={
            "component": f"{PKG}/.MainActivity",
            "extras": {"heads_up": {"type": "boolean", "value": True}}})
        shot("sysui-heads-up", "System UI: a heads-up notification")
    finally:
        print(f"simulator exited {sim.close()}", flush=True)


def host_drawn_bar(sim: Simulator, out: Path, shots: list[dict], only: set[str] | None) -> None:
    """`--host-status-bar`: the bar drawn by the host from the device's world, over an app, the
    home screen and a cutout, with the battery charging."""
    shot = shooter(sim, out, shots, only)
    try:
        sim.wait_for(lambda o: o.get("event") == "ready", 300, "ready")
        sim.command("permissions", package=PKG, grant=["android.permission.POST_NOTIFICATIONS"])
        sim.command("startActivity", intent={"component": f"{PKG}/.MainActivity"})
        heads_up_gone(sim)
        shot("sysui-host-bar-app", "System UI, host-drawn bar: an app, its notifications in the bar")
        sim.command("battery", level=42, charging=True)
        sim.command("home")
        shot("sysui-host-bar-home", "System UI, host-drawn bar: the home screen, charging")
        sim.command("display", cutout="punch-hole")
        shot("sysui-host-bar-cutout", "System UI, host-drawn bar: around a punch-hole cutout")
        sim.command("display", cutout="none")
    finally:
        print(f"simulator --host-status-bar exited {sim.close()}", flush=True)


if __name__ == "__main__":
    sys.exit(main())
