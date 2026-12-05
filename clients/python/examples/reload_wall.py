"""Idea 4: one edit, a wall of devices: live reload into many simulators at once.

`--live` reloads one session after each edit, and a scenario's `matrix` shows many configurations
of a finished build. This puts the two together: it starts one simulator per cell (device × theme ×
font scale), all on the same `--project`, watches the module's `src/`, and after each edit reloads
them one after another. The first `reload` runs the build; the rest find it already done and only
pick up the changed classes. Then it screenshots each and rewrites `index.html`, which refreshes
itself, so a browser beside the editor shows every configuration a second or two after a save.

    python3 examples/reload_wall.py --project . --module app \
        --devices phone,foldable,tablet --themes day,night --font-scales 1.0,1.5
"""

from __future__ import annotations

import argparse
import itertools
import os
import time
from concurrent.futures import ThreadPoolExecutor

from _proto import Simulator, SimulatorError, write_contact_sheet


def newest_mtime(root: str) -> float:
    newest = 0.0
    for folder, _, files in os.walk(root):
        for name in files:
            newest = max(newest, os.path.getmtime(os.path.join(folder, name)))
    return newest


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("--project", required=True)
    parser.add_argument("--module", default="app")
    parser.add_argument("--devices", default="phone,tablet")
    parser.add_argument("--themes", default="day,night")
    parser.add_argument("--font-scales", default="1.0")
    parser.add_argument("--out", default="build/reload-wall")
    opts, extra = parser.parse_known_args()

    cells = list(
        itertools.product(
            opts.devices.split(","), opts.themes.split(","), opts.font_scales.split(",")
        )
    )
    print(f"starting {len(cells)} simulators")

    def start(cell):
        device, theme, scale = cell
        sim = Simulator(
            args=["--project", opts.project, "--module", opts.module, "--font-scale", scale, *extra]
        )
        sim.cmd("device", value=device)
        if theme == "night":
            sim.cmd("qualifiers", value="+night")
        return sim

    with ThreadPoolExecutor(len(cells)) as pool:
        sims = list(pool.map(start, cells))

    def shoot(generation: int, notes: list[str]) -> None:
        sheet = []
        for i, ((device, theme, scale), sim) in enumerate(zip(cells, sims)):
            image = f"g{generation}/{i:02d}.png"
            sim.screenshot(os.path.join(opts.out, image))
            sheet.append(
                {"image": image, "caption": f"{device} · {theme} · {scale}×", "detail": notes[i],
                 "bad": notes[i].startswith("error")}
            )
        page = write_contact_sheet(os.path.join(opts.out, "index.html"), f"edit {generation}", sheet)
        with open(page) as f:
            html = f.read().replace("<head>", '<head><meta http-equiv="refresh" content="2">', 1)
        with open(page, "w") as f:
            f.write(html)

    src = os.path.join(opts.project, *opts.module.strip(":").split(":"), "src")
    generation = 0
    shoot(generation, ["launched"] * len(sims))
    print(f"watching {src}; open {os.path.join(opts.out, 'index.html')}")
    seen = newest_mtime(src)
    try:
        while True:
            time.sleep(0.4)
            now = newest_mtime(src)
            if now <= seen:
                continue
            time.sleep(0.4)  # let a burst of saves settle
            seen = newest_mtime(src)
            generation += 1
            notes = []
            started = time.time()
            for sim in sims:
                try:
                    reply = sim.cmd("reload", timeout=600)
                    notes.append(f"{reply.get('mode')} in {reply.get('build', {}).get('ms', '?')} ms")
                except SimulatorError as e:
                    notes.append(f"error: {str(e)[:200]}")
            shoot(generation, notes)
            print(f"edit {generation}: {len(sims)} reloaded in {time.time() - started:.1f}s ({notes[0]})")
    except KeyboardInterrupt:
        pass
    finally:
        for sim in sims:
            sim.close()


if __name__ == "__main__":
    main()
