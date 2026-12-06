#!/usr/bin/env python3
"""Display lists against screenshots, measured on sample apps: what recording a frame costs, how big
it is and how much of it is still pixels, and what drawing it in a browser costs.

    display_list_benchmark.py --cli <android-simulator> [--java <JDK 21>] [--runs 5]
        --app sysui=samples/sysui/build/outputs/apk/debug/sysui-debug.apk \\
        --app wearsysui=samples/wearsysui/build/outputs/apk/debug/wearsysui-debug.apk \\
        [--out build/display-list-benchmark]

Each app launches headless (`sysui` with `--launcher`), and each of its scenes is measured once it
is quiet:
- `screenshot` (a PNG) and `displayList` with `reset` (a whole frame, its images included), each
  round trip timed [--runs] times over the control channel, both written to a file;
- the frame's size, and the shares of it that are images, rasters (draws the format can't
  describe) and the rest (operations), with its `draws` and `rasters` counts;
- `displayList` without `reset`, [--runs] times on the quiet screen: the steady-state frame, its
  images already sent;
- in Chromium (Playwright, through `display_list_draw.js`): `prepare` (decoding the frame's images
  and rasters) and `draw` at 1x and 2x, against decoding the screenshot and drawing it scaled.

With `--rc` (experimental), each scene's frame and steady-state frame are also written as Remote
Compose documents (`:simulator-displaylist-rc`, their images as URLs): their sizes, and in Chromium
(`display_list_rc_draw.js`) rc-players' TypeScript player loading and drawing the frame's document,
and how many of its pixels differ from displaylist.js and from the screenshot.

Prints a markdown table per measure, and writes them with the raw numbers to `--out`.
"""

from __future__ import annotations

import argparse
import json
import os
import statistics
import subprocess
import sys
import time
from pathlib import Path

ROOT = Path(__file__).resolve().parents[2]
sys.path.insert(0, str(ROOT / ".github" / "scripts"))
from simulator_smoke import Simulator  # noqa: E402

SETTLE_S = 2.0
SYSUI = "ee.schimke.composeai.samples.sysui"

# Each app's extra launch flags and its scenes: a name and the commands that reach it.
APPS: dict[str, dict] = {
    "sysui": {
        "flags": ["--launcher"],
        "scenes": [
            ("app", [("startActivity", {"intent": {"component": f"{SYSUI}/.MainActivity"}})]),
            ("shade", [("notifications", {"op": "open"})]),
            ("home", [("notifications", {"op": "close"}), ("home", {})]),
            ("drawer", [("drawer", {"action": "open"})]),
        ],
    },
}
DEFAULT_APP = {"flags": [], "scenes": [("launch", [])]}


def median(values: list[float]) -> float:
    return statistics.median(values) if values else float("nan")


def timed(sim: Simulator, cmd: str, **fields) -> tuple[float, dict]:
    start = time.perf_counter()
    result = sim.command(cmd, **fields)
    return (time.perf_counter() - start) * 1000, result


def shares(frame: dict, size: int) -> dict:
    """The bytes of [frame]'s images and rasters (base64 PNG, as sent), against its [size]. A
    raster's pixels are an image, by the id its op names."""
    raster_ids = {str(op[5]) for op in frame["ops"] if op[0] == "raster" and len(op) > 5}
    sent = frame.get("images") or {}
    rasters = sum(len(image.get("png", "")) for id, image in sent.items() if id in raster_ids)
    images = sum(len(image.get("png", "")) for image in sent.values()) - rasters
    return {
        "imageBytes": images,
        "rasterBytes": rasters,
        "opBytes": size - images - rasters,
        "draws": frame.get("draws", 0),
        "rasters": frame.get("rasters", 0),
        "ops": len(frame["ops"]),
        "width": frame["width"],
        "height": frame["height"],
    }


def measure_app(name: str, apk: str, args, out: Path) -> list[dict]:
    spec = APPS.get(name, DEFAULT_APP)
    subcommand = [] if Path(args.cli).name == "android-simulator" else ["android-simulator"]
    command = [args.cli, *subcommand, apk, "--headless", "--control", "stdio", *spec["flags"]]
    if args.java:
        command += ["--java", args.java]
    app_out = out / name
    app_out.mkdir(parents=True, exist_ok=True)
    sim = Simulator(command, app_out / "simulator.stderr.log", dict(os.environ))
    rows = []
    try:
        sim.wait_for(lambda o: o.get("event") == "ready", 600, "ready")
        if name == "sysui":
            sim.command("permissions", package=SYSUI, grant=["android.permission.POST_NOTIFICATIONS"])
        for scene, steps in spec["scenes"]:
            for cmd, fields in steps:
                sim.command(cmd, **fields)
            time.sleep(SETTLE_S)
            png = app_out / f"{scene}.png"
            frame_path = app_out / f"{scene}.displaylist.json"
            steady_path = app_out / f"{scene}.steady.displaylist.json"
            shot_ms, frame_ms, steady_ms, steady_sizes = [], [], [], []
            for _ in range(args.runs):
                ms, _ = timed(sim, "screenshot", path=str(png))
                shot_ms.append(ms)
                ms, _ = timed(sim, "displayList", reset=True, path=str(frame_path))
                frame_ms.append(ms)
                # The same quiet screen again: its images were sent with the frame before.
                ms, _ = timed(sim, "displayList", path=str(steady_path))
                steady_ms.append(ms)
                steady_sizes.append(steady_path.stat().st_size)
            frame = json.loads(frame_path.read_text())
            size = frame_path.stat().st_size
            rows.append(
                {
                    "app": name,
                    "scene": scene,
                    "png": str(png),
                    "frame": str(frame_path),
                    "pngBytes": png.stat().st_size,
                    "frameBytes": size,
                    "steadyBytes": int(median(steady_sizes)),
                    "screenshotMs": median(shot_ms),
                    "frameMs": median(frame_ms),
                    "steadyMs": median(steady_ms),
                    **shares(frame, size),
                }
            )
            print(f"measured {name}/{scene}", flush=True)
    finally:
        code = sim.close()
        print(f"{name}: simulator exited {code}", flush=True)
    return rows


def browser(rows: list[dict], out: Path, runs: int) -> None:
    """Adds each row's Chromium timings from display_list_draw.js."""
    jobs = out / "draw-jobs.json"
    jobs.write_text(json.dumps([{"frame": r["frame"], "png": r["png"]} for r in rows]))
    script = Path(__file__).with_name("display_list_draw.js")
    renderer = ROOT / "simulator/service/src/main/resources/simulator-web/displaylist.js"
    result = subprocess.run(
        ["node", str(script), str(renderer), str(jobs), str(runs)],
        check=True,
        capture_output=True,
        text=True,
    )
    for row, timing in zip(rows, json.loads(result.stdout)):
        row.update(timing)


def remote_compose(rows: list[dict], runs: int) -> None:
    """Adds each row's Remote Compose document sizes and Chromium timings (experimental)."""
    gradle = [str(ROOT / "gradlew"), "-q", "-p", str(ROOT)]
    subprocess.run([*gradle, ":simulator-service:stageRcPlayer"], check=True)
    jobs = []
    for row in rows:
        frame = Path(row["frame"])
        steady = frame.with_name(frame.name.replace(".displaylist.json", ".steady.displaylist.json"))
        out = frame.with_name(frame.name.replace(".displaylist.json", ".rc"))
        args = f"{out} /images/ {frame} {steady}"
        subprocess.run(
            [*gradle, ":simulator-displaylist-rc:displayListRc", f"--args={args}"], check=True
        )
        images = sum(f.stat().st_size for f in (out / "images").iterdir())
        row.update(
            {
                "rcBytes": (out / "0.rc").stat().st_size,
                "rcSteadyBytes": (out / "1.rc").stat().st_size,
                "rcImageBytes": images,
            }
        )
        jobs.append(
            {"doc": str(out / "0.rc"), "images": str(out / "images"), "frame": row["frame"],
             "png": row["png"]}
        )
    jobs_path = Path(rows[0]["frame"]).parents[1] / "rc-jobs.json"
    jobs_path.write_text(json.dumps(jobs))
    bundle = ROOT / "simulator/service/build/generated/rc-player/rc-player/bundle.js"
    renderer = ROOT / "simulator/service/src/main/resources/simulator-web/displaylist.js"
    result = subprocess.run(
        ["node", str(Path(__file__).with_name("display_list_rc_draw.js")), str(bundle),
         str(renderer), str(jobs_path), str(runs)],
        check=True,
        capture_output=True,
        text=True,
    )
    for row, timing in zip(rows, json.loads(result.stdout)):
        row.update(timing)


def kib(n: float) -> str:
    return f"{n / 1024:,.1f}"


def tables(rows: list[dict]) -> str:
    def pct(part: float, whole: float) -> str:
        return f"{100 * part / whole:.0f}%" if whole else "–"

    lines = [
        "| Scene | Size | Screenshot ms | Frame ms | PNG KiB | Frame KiB | Images | Rasters | Ops |"
        " Draws (rasters) | Steady KiB | Steady ms |",
        "|---|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
    ]
    for r in rows:
        lines.append(
            f"| {r['app']}/{r['scene']} | {r['width']}×{r['height']} | {r['screenshotMs']:.0f} |"
            f" {r['frameMs']:.0f} | {kib(r['pngBytes'])} | {kib(r['frameBytes'])} |"
            f" {pct(r['imageBytes'], r['frameBytes'])} | {pct(r['rasterBytes'], r['frameBytes'])} |"
            f" {pct(r['opBytes'], r['frameBytes'])} | {r['draws']} ({r['rasters']}) |"
            f" {kib(r['steadyBytes'])} | {r['steadyMs']:.0f} |"
        )
    if rows and "drawMs1" in rows[0]:
        lines += [
            "",
            "| Scene | Prepare ms | Draw 1× ms | Draw 2× ms | PNG decode ms | PNG draw 1× ms |"
            " PNG draw 2× ms | Differ |",
            "|---|---:|---:|---:|---:|---:|---:|---:|",
        ]
        for r in rows:
            lines.append(
                f"| {r['app']}/{r['scene']} | {r['prepareMs']:.1f} | {r['drawMs1']:.1f} |"
                f" {r['drawMs2']:.1f} | {r['pngDecodeMs']:.1f} | {r['pngDrawMs1']:.1f} |"
                f" {r['pngDrawMs2']:.1f} | {r['differPct']:.2f}% |"
            )
    if rows and "rcBytes" in rows[0]:
        lines += [
            "",
            "| Scene | RC KiB | RC steady KiB | RC images KiB | Load cold ms | Load ms | Draw ms |"
            " RC vs displaylist.js | RC vs screenshot | displaylist.js vs screenshot |",
            "|---|---:|---:|---:|---:|---:|---:|---:|---:|---:|",
        ]
        for r in rows:
            lines.append(
                f"| {r['app']}/{r['scene']} | {kib(r['rcBytes'])} | {kib(r['rcSteadyBytes'])} |"
                f" {kib(r['rcImageBytes'])} | {r.get('rcLoadColdMs', 0):.1f} |"
                f" {r.get('rcLoadMs', 0):.1f} | {r.get('rcDrawMs', 0):.1f} |"
                f" {r.get('rcVsDisplayListPct', 0):.2f}% | {r.get('rcVsScreenshotPct', 0):.2f}% |"
                f" {r.get('displayListVsScreenshotPct', 0):.2f}% |"
            )
    return "\n".join(lines)


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--cli", required=True)
    ap.add_argument("--java")
    ap.add_argument("--app", action="append", required=True, help="name=path/to.apk")
    ap.add_argument("--runs", type=int, default=5)
    ap.add_argument("--out", default="build/display-list-benchmark")
    ap.add_argument("--no-browser", action="store_true")
    ap.add_argument("--rc", action="store_true", help="also Remote Compose documents (experimental)")
    args = ap.parse_args()
    out = Path(args.out).absolute()
    out.mkdir(parents=True, exist_ok=True)
    rows: list[dict] = []
    for app in args.app:
        name, _, apk = app.partition("=")
        rows += measure_app(name, str(Path(apk).absolute()), args, out)
    if not args.no_browser:
        browser(rows, out, max(args.runs, 10))
    if args.rc and rows:
        remote_compose(rows, max(args.runs, 10))
    (out / "results.json").write_text(json.dumps(rows, indent=2) + "\n")
    table = tables(rows)
    (out / "results.md").write_text(table + "\n")
    print(table)
    return 0


if __name__ == "__main__":
    sys.exit(main())
