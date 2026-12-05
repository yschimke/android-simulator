"""Idea 9: a contact sheet of every screen an app can reach.

`check`'s `navigation` taps the first screen's labels one level deep. This walks further: depth
first, it taps each clickable label, screenshots each screen it has not seen before, comes back with
Back (restarting the app if Back left it), and writes `index.html` with one picture per screen and
the path of taps that reaches it. `--theme night` and `--font-scale 1.3` repeat the run under those,
so one sheet per look.

    python3 examples/screen_gallery.py app-debug.apk --out build/gallery --max-screens 40
"""

from __future__ import annotations

import argparse
import os

from _proto import Simulator, SimulatorError, clickables, label_of, screen_key, write_contact_sheet

# Labels a crawl should not press: they leave, delete or spend.
AVOID = ("sign out", "log out", "delete", "remove", "uninstall", "buy", "purchase", "pay", "reset")


def crawl(sim: Simulator, out_dir: str, max_screens: int, max_depth: int) -> list[dict]:
    seen: dict[str, dict] = {}
    home = screen_key(sim)

    def shoot(key: str, path: list[str]) -> None:
        image = f"screens/{len(seen):03d}-{key}.png"
        sim.screenshot(os.path.join(out_dir, image))
        errors = sim.app_errors()
        seen[key] = {
            "image": image,
            "caption": " › ".join(path) or "(start)",
            "detail": sim.activity() or "",
            "bad": bool(errors),
        }
        print(f"[{len(seen)}] {seen[key]['caption']}")

    def back_to(key: str, path: list[str]) -> bool:
        """Gets back to the screen [key], by Back or by replaying [path] from a fresh start."""
        sim.back()
        if screen_key(sim) == key:
            return True
        sim.cmd("restart")
        sim.wait_still()
        for label in path:
            try:
                sim.tap(label)
            except SimulatorError:
                return False
        return screen_key(sim) == key

    def visit(path: list[str]) -> None:
        key = screen_key(sim)
        if key in seen or len(seen) >= max_screens:
            return
        shoot(key, path)
        if len(path) >= max_depth:
            return
        for node in clickables(sim):
            label = label_of(node)
            if any(word in label.lower() for word in AVOID) or len(seen) >= max_screens:
                continue
            try:
                sim.tap(label)
            except SimulatorError:
                continue
            if screen_key(sim) != key:
                visit(path + [label])
                if not back_to(key, path):
                    return

    sim.wait_still()
    visit([])
    if home not in seen:
        shoot(home, [])
    return list(seen.values())


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apk")
    parser.add_argument("--out", default="build/gallery")
    parser.add_argument("--max-screens", type=int, default=30)
    parser.add_argument("--max-depth", type=int, default=4)
    parser.add_argument("--theme", choices=["day", "night"], default="day")
    parser.add_argument("--font-scale", default=None)
    parser.add_argument("--device", default=None, help="a --device preset (phone, tablet, foldable…)")
    parser.add_argument("--window", action="store_true", help="watch it crawl")
    opts, extra = parser.parse_known_args()

    args = list(extra)
    if opts.font_scale:
        args += ["--font-scale", opts.font_scale]
    if opts.device:
        args += ["--device", opts.device]
    with Simulator([opts.apk], args=args, window=opts.window) as sim:
        sim.permissions(policy="grant")
        if opts.theme == "night":
            sim.cmd("qualifiers", value="+night")
        cells = crawl(sim, opts.out, opts.max_screens, opts.max_depth)
    page = write_contact_sheet(
        os.path.join(opts.out, "index.html"), f"{os.path.basename(opts.apk)}: {len(cells)} screens", cells
    )
    print(f"wrote {page}")


if __name__ == "__main__":
    main()
