"""Idea 7: record a session as you drive it, and get the `--scenario` that replays it.

Scenarios are written by hand. This writes one as you go: a small REPL over a running simulator
(with `--window` to watch it) where each line you type is done at once and kept as a step, with a
`waitFor` added after each tap for a label that appeared, so the replay waits for the screen the
recording saw instead of for a fixed time. `snap <name>` keeps a snapshot step, `expect <label>` an
assertion that it is shown. On `save` (or end of input) it writes the YAML.

    python3 examples/scenario_recorder.py app-debug.apk --window --out build/recorded.yaml
    > tap Settings
    > tap Dark theme
    > expect Dark theme is on
    > snap settings-dark
    > save
    android-simulator app-debug.apk --scenario build/recorded.yaml

Commands: `tap <label>`, `type <text>`, `back`, `key <KEY>`, `wait`, `snap <name>`,
`expect <label>`, `chaos <command> <json args>` (any control command, recorded verbatim, such as
`chaos network {"mode":"offline"}`), `show` (the labels on screen), `undo`, `save`.
"""

from __future__ import annotations

import argparse
import json
import os
import shlex

from _proto import Simulator, SimulatorError, write_scenario


def appeared(before: list[str], after: list[str]) -> str | None:
    """A label shown now that was not before: the one a replay should wait for. Prefers longer,
    title-like labels over digits and single characters."""
    new = [t for t in after if t not in before and len(t) > 2 and not t.isdigit()]
    return max(new, key=len) if new else None


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apk")
    parser.add_argument("--out", default="build/recorded.yaml")
    parser.add_argument("--name", default=None)
    parser.add_argument("--window", action="store_true")
    opts, extra = parser.parse_known_args()

    steps: list[dict] = [{"permissions": {"policy": "grant"}}]
    with Simulator([opts.apk], args=extra, window=opts.window) as sim:
        sim.permissions(policy="grant")
        sim.wait_still()
        print("recording; `show` lists the labels, `save` writes the scenario")
        while True:
            try:
                line = input("> ").strip()
            except EOFError:
                break
            if not line:
                continue
            verb, _, rest = line.partition(" ")
            before = sim.texts()
            try:
                if verb == "tap":
                    sim.tap(rest)
                    steps.append({"tap": rest})
                    label = appeared(before, sim.texts())
                    if label:
                        steps.append({"waitFor": label})
                elif verb == "type":
                    sim.type_text(rest)
                    steps.append({"cmd": "text", "text": rest})
                elif verb == "back":
                    sim.back()
                    steps.append({"cmd": "back"})
                elif verb == "key":
                    sim.key(rest)
                    steps.append({"cmd": "key", "key": rest})
                elif verb == "wait":
                    sim.wait_still()
                    steps.append({"cmd": "wait", "until": "still"})
                elif verb == "snap":
                    steps.append({"cmd": "wait", "until": "still", "snapshot": rest or f"s{len(steps)}"})
                elif verb == "expect":
                    sim.wait_for(rest, timeout=5)
                    steps.append({"waitFor": rest, "expect": {"shown": rest, "appErrors": 0}})
                elif verb == "chaos":
                    command, _, args = rest.partition(" ")
                    payload = json.loads(args) if args else {}
                    sim.cmd(command, **payload)
                    steps.append({"cmd": command, **payload})
                elif verb == "show":
                    print("  " + " · ".join(shlex.quote(t) for t in sim.texts()[:40]))
                elif verb == "undo":
                    if len(steps) > 1:
                        print(f"  dropped {steps.pop()} (the app is not rewound)")
                elif verb == "save":
                    break
                else:
                    print(f"  unknown: {verb}")
            except (SimulatorError, json.JSONDecodeError) as e:
                print(f"  not recorded: {e}")
            errors = sim.app_errors()
            if errors:
                print(f"  ! the app has reported {len(errors)} error(s); the last: {str(errors[-1])[:200]}")

    name = opts.name or os.path.splitext(os.path.basename(opts.out))[0]
    print(f"wrote {write_scenario(opts.out, name, steps)} ({len(steps)} steps)")


if __name__ == "__main__":
    main()
