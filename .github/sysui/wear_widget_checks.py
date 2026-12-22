#!/usr/bin/env python3
"""Checks that the simulator shows a Wear Widget's layout faults, on each host a watch has: the
compatibility tile, Wear OS 7's page per widget, and the scrolling list of widgets Samsung's watches
have.

    wear_widget_checks.py --cli <android-simulator> --apk <wearwidgets.apk> [--java <JDK 21>]
                          [--sdk 36] [--screen 227] [--renderer base] [--out DIR]

samples/wearwidgets has a correct widget, one widget per fault, and one that draws the frame its
host reported. Each fault must be measured in its widget and in no other, from the screenshot: the
view hierarchy has a text's laid-out bounds, which a clip does not change.

Writes a screenshot per widget and host, the first-draw captures, and `report.json`. Exits 1 when a
fault is missed or a correct widget is flagged. Standard library only.
"""

from __future__ import annotations

import argparse
import json
import os
import sys
import time
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "scripts"))
from simulator_smoke import Simulator, decode_png  # noqa: E402

PKG = "ee.schimke.composeai.samples.wearwidgets"
WIDGETS = ["Correct", "ClippedLabel", "CurvedEdge", "LateText", "Frame"]
HOSTS = {"list": "the widgets list", "tiles": "compatibility tiles",
         "pages": "a page for each widget"}
SETTLE_S = 2.0
# LateText shows its text four to five seconds after it is asked for.
LATE_SETTLE_S = 7.0

RED, BLUE = (255, 0, 0), (0, 0, 255)
REPORTED, OUTSIDE = (0, 255, 255), (255, 0, 255)
SURFACE_LUMA = 38


class Image:
    def __init__(self, path: Path):
        self.width, self.height, self.rows = decode_png(path.read_bytes())

    def pixel(self, x: int, y: int) -> tuple[int, int, int]:
        return tuple(self.rows[y][x * 4 : x * 4 + 3])  # type: ignore[return-value]

    def count(self, color: tuple[int, int, int], bounds: list[int]) -> int:
        x0, y0, x1, y1 = self.clamp(bounds)
        return sum(
            all(abs(a - b) <= 40 for a, b in zip(self.pixel(x, y), color))
            for y in range(y0, y1)
            for x in range(x0, x1)
        )

    def ink_rows(self, bounds: list[int]) -> int:
        """How many pixel rows of [bounds] have text in them: light grey over the dark surface."""
        x0, y0, x1, y1 = self.clamp(bounds)
        return sum(
            any(min(self.pixel(x, y)) > SURFACE_LUMA + 60 for x in range(x0, x1))
            for y in range(y0, y1)
        )

    def ink_columns(self, bounds: list[int]) -> list[int]:
        """The first and last pixel columns of [bounds] with text in them, from its left edge;
        empty without any."""
        x0, y0, x1, y1 = self.clamp(bounds)
        ink = [x - x0 for x in range(x0, x1)
               if any(min(self.pixel(x, y)) > SURFACE_LUMA + 60 for y in range(y0, y1))]
        return [ink[0], ink[-1]] if ink else []

    def clamp(self, bounds: list[int]) -> tuple[int, int, int, int]:
        x0, y0, x1, y1 = bounds
        return max(0, x0), max(0, y0), min(self.width, x1), min(self.height, y1)


def nodes(node: dict):
    yield node
    for child in node.get("windows", []) + node.get("children", []):
        yield from nodes(child)


def widget_of(hierarchy: dict, name: str) -> tuple[list[int], dict[str, list[int]]]:
    """[name]'s bounds on screen, and its texts' laid-out bounds."""
    for node in nodes(hierarchy):
        if node.get("resourceId") == "sim:id/widget" and node["desc"].endswith(f".{name}Widget"):
            return node["bounds"], {n["text"]: n["bounds"] for n in nodes(node) if n.get("text")}
    raise AssertionError(f"{name} is not on screen")


def measure(image: Image, bounds: list[int], texts: dict[str, list[int]]) -> dict:
    label, last = image.ink_rows(texts["Room 1"]), image.ink_rows(texts["Room 3"])
    avatar, last_avatar = image.count(RED, bounds), image.count(BLUE, bounds)
    # A pixel of antialiasing either way is not a cut.
    clipped = last < label - 1
    return {
        "labelRows": label,
        "lastLabelRows": last,
        "avatarPixels": avatar,
        "lastAvatarPixels": last_avatar,
        "clippedLabel": clipped,
        # A clip under the last row cuts its image too: only an image cut beside a whole label
        # crossed the container's edge.
        "curvedEdge": not clipped and last_avatar < avatar * 0.97,
    }


def first_draw(sim: Simulator, host: str, name: str, out: Path) -> dict:
    """Whether the first frame with [name]'s images in it has its text too."""
    # Changing the layout has every widget asked for a new document.
    sim.command("tiles", op="layout", value="tiles" if host == "list" else "list")
    show = {"op": "show", "component": f"{PKG}.{name}Widget"}
    path = out / f"{host}-{name}-first-draw"
    sim.command(
        "capture",
        start=[{"tiles": {"op": "layout", "value": host}}, {"tiles": show}],
        until={"ms": 3000},
        path=str(path),
        contactSheet=False,
    )
    bounds, texts = widget_of(sim.command("hierarchy"), name)
    for frame in sorted(path.glob("frame-*.png"))[1:]:
        image = Image(frame)
        if image.count(RED, bounds):
            return {"frame": frame.name, "lateText": not image.ink_rows(texts["Room 1"])}
    raise AssertionError(f"{name} never drew its images in {path}")


def frame_ring(image: Image, bounds: list[int]) -> dict:
    return {
        "reportedPixels": image.count(REPORTED, bounds),
        "outsidePixels": image.count(OUTSIDE, bounds),
    }


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    ap.add_argument("--cli", required=True)
    ap.add_argument("--apk", required=True)
    ap.add_argument("--java")
    ap.add_argument("--sdk", default="36")
    ap.add_argument("--screen", type=int, default=227, help="the round screen's size in dp")
    ap.add_argument("--renderer", choices=("base", "latest"), default="base",
                    help="the watch renderer whose operations the widgets may use")
    ap.add_argument("--out", default="build/wear-widget-checks")
    args = ap.parse_args()
    out = Path(args.out).absolute()
    out.mkdir(parents=True, exist_ok=True)

    command = [args.cli, args.apk, "--headless", "--control", "stdio", "--launcher",
               "--sdk", args.sdk,
               "--qualifiers", f"w{args.screen}dp-h{args.screen}dp-round-watch-xhdpi"]
    if args.java:
        command += ["--java", args.java]
    sim = Simulator(command, out / "simulator.stderr.log", dict(os.environ))
    report: dict = {"screenDp": args.screen, "sdk": args.sdk, "renderer": args.renderer,
                    "hosts": {}}
    problems: list[str] = []

    def expect(what: str, actual, wanted) -> None:
        ok = actual == wanted
        print(f"{'ok  ' if ok else 'FAIL'} {what}: {actual}", flush=True)
        if not ok:
            problems.append(f"{what} is {actual}, not {wanted}")

    try:
        sim.wait_for(lambda o: o.get("event") == "ready", 300, "ready")
        sim.command("tiles", op="renderer", value=args.renderer)
        for host in HOSTS:
            results: dict = {}
            report["hosts"][host] = results
            sim.command("tiles", op="layout", value=host)
            for name in WIDGETS:
                sim.command("tiles", op="show", component=f"{PKG}.{name}Widget")
                time.sleep(LATE_SETTLE_S if name == "LateText" else SETTLE_S)
                shot = out / f"{host}-{name}.png"
                sim.command("screenshot", path=str(shot))
                bounds, texts = widget_of(sim.command("hierarchy"), name)
                image = Image(shot)
                if name == "Frame":
                    results[name] = frame_ring(image, bounds)
                    # A widget with a page of its own is drawn larger than the size it reports.
                    expect(f"{host}/{name} drawn past its reported size",
                           results[name]["outsidePixels"] > 0, host != "list")
                    if host == "tiles":
                        # Wear OS 7's emulator leaves a sixth of the screen under the tile.
                        gap = image.height - bounds[3]
                        expect("tiles/Frame sits below the centre",
                               abs(gap - image.height / 6) <= 1, True)
                    if host == "pages":
                        # Wear OS 7's emulator centres it, to within a pixel of rounding.
                        gaps = [bounds[0] - (image.width - bounds[2]),
                                bounds[1] - (image.height - bounds[3])]
                        expect("pages/Frame is centred",
                               all(abs(gap) <= 2 for gap in gaps), True)
                    continue
                results[name] = measure(image, bounds, texts)
                for fault in ("clippedLabel", "curvedEdge"):
                    expect(f"{host}/{name} {fault}", results[name][fault],
                           name.lower() == fault.lower())
            described = sim.command("tiles", op="list")["available"]
            results["frame"] = next(
                w["frame"] for w in described if w["component"].endswith(".FrameWidget"))
            for name in ("Correct", "LateText"):
                results[name].update(first_draw(sim, host, name, out))
                expect(f"{host}/{name} lateText", results[name]["lateText"], name == "LateText")
        # A watch's renderer draws centred text to the right of the box that wraps it, and cuts it.
        sim.command("tiles", op="show", component=f"{PKG}.CenteredTextWidget")
        time.sleep(SETTLE_S)
        shot = out / f"{host}-CenteredText.png"
        sim.command("screenshot", path=str(shot))
        _, texts = widget_of(sim.command("hierarchy"), "CenteredText")
        results = report["centeredText"] = {}
        # As measured on Wear OS 7.0 (renderer 1.6.1, `base`) and 7.1 (1.6.5, `latest`). Only the
        # later one lays out text that would fit as a paragraph because it has more lines to use.
        for text, whole in (("Filled for width", True), ("Clip one line", True),
                            ("Ellipsis one line", False), ("Ellipsis at end", False),
                            ("Ellipsis two lines", args.renderer == "base")):
            ink = Image(shot).ink_columns(texts[text])
            width = texts[text][2] - texts[text][0]
            results[text] = {"ink": ink, "width": width}
            expect(f"{text!r} is whole and centred",
                   bool(ink) and abs(ink[0] - (width - 1 - ink[1])) <= 6, whole)
        # The widget shows the count of the document it has: the app has it updated, or not.
        show = {"op": "show", "component": f"{PKG}.CounterWidget"}
        for update, count in (("none", 0), ("one", 2), ("all", 3)):
            sim.command("tiles", **show)
            time.sleep(SETTLE_S)
            sim.command("startActivity",
                        intent={"component": f"{PKG}/.MainActivity", "extras": {"update": update}})
            time.sleep(SETTLE_S)
            sim.command("tiles", **show)
            time.sleep(SETTLE_S)
            sim.command("screenshot", path=str(out / f"Counter-update-{update}.png"))
            _, texts = widget_of(sim.command("hierarchy"), "Counter")
            expect(f"Counter after update {update}", list(texts), [f"Count {count}"])
    finally:
        report["problems"] = problems
        (out / "report.json").write_text(json.dumps(report, indent=2) + "\n")
        sim.close()
    print(f"{len(problems)} problems; {out / 'report.json'}")
    return 1 if problems else 0


if __name__ == "__main__":
    sys.exit(main())
