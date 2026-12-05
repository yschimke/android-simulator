"""Idea 3: one app on every form factor at once, side by side.

A launch already picks the form factor from the APK, pairs a phone and a watch (`--pair`), and
connects glasses beside a phone. This starts the same APKs as each of `phone`, `wear`, `car`,
`glimmer` and `xr` (`--form-factor`) in parallel and writes a contact sheet of how each looks and
what each failed at. The point is the question "what does my app do on a car screen?" answered in
one command, before anyone has written a car UI.

    python3 examples/every_form_factor.py app-debug.apk --out build/everywhere
    python3 examples/every_form_factor.py app-debug.apk --form-factors phone,car
"""

from __future__ import annotations

import argparse
import os
from concurrent.futures import ThreadPoolExecutor

from _proto import Simulator, SimulatorError, write_contact_sheet

FORM_FACTORS = ["phone", "wear", "car", "glimmer", "xr"]


def run_one(apks: list[str], form_factor: str, out: str, extra: list[str]) -> dict:
    image = f"{form_factor}.png"
    try:
        with Simulator(apks, args=["--form-factor", form_factor, *extra], ready_timeout=300) as sim:
            sim.permissions(policy="grant")
            sim.wait_still()
            sim.screenshot(os.path.join(out, image))
            errors = sim.app_errors()
            info = sim.info()
            detail = f"{info.get('activity') or 'no activity'}; {len(errors)} app errors"
            if errors:
                detail += f": {str(errors[0])[:160]}"
            return {"image": image, "caption": form_factor, "detail": detail, "bad": bool(errors)}
    except SimulatorError as e:
        return {"image": image, "caption": form_factor, "detail": f"did not start: {e}", "bad": True}


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apks", nargs="+")
    parser.add_argument("--form-factors", default=",".join(FORM_FACTORS))
    parser.add_argument("--out", default="build/everywhere")
    opts, extra = parser.parse_known_args()

    chosen = opts.form_factors.split(",")
    with ThreadPoolExecutor(len(chosen)) as pool:
        cells = list(pool.map(lambda ff: run_one(opts.apks, ff, opts.out, extra), chosen))
    for cell in cells:
        print(f"{'✗' if cell['bad'] else '✓'} {cell['caption']}: {cell['detail']}")
    title = f"{os.path.basename(opts.apks[0])} on {len(cells)} form factors"
    print(f"wrote {write_contact_sheet(os.path.join(opts.out, 'index.html'), title, cells)}")


if __name__ == "__main__":
    main()
