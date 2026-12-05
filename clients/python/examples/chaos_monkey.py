"""Idea 8: a seeded chaos monkey that writes the scenario reproducing whatever it broke.

`check` tries one adversity at a time (`offline`, `recreate`, `darkTheme`, …). This mixes them with
real use: random taps on what can be tapped, interleaved with the world going wrong: the network
dropping to offline, 2G or a captive portal, the battery running low, the screen rotating or
folding, night mode, a locale with long words, a bigger font, a jump across time zones, process
death, Back at a bad moment. Every action is a scenario step, so the run is a list of steps; when
the app reports an error, the steps up to it are written as a `--scenario` that replays it.

    python3 examples/chaos_monkey.py app-debug.apk --seed 7 --steps 200 --out build/chaos
    android-simulator app-debug.apk --scenario build/chaos/repro-7.yaml
"""

from __future__ import annotations

import argparse
import os
import random

from _proto import Simulator, SimulatorError, clickables, label_of, write_scenario

# The world going wrong, each a control command as a scenario step, with a weight.
CHAOS: list[tuple[int, dict]] = [
    (3, {"cmd": "network", "mode": "offline"}),
    (2, {"cmd": "network", "mode": "cellular", "cellular": "2g", "latencyMs": 2000}),
    (1, {"cmd": "network", "mode": "captive"}),
    (4, {"cmd": "network", "mode": "wifi"}),
    (2, {"cmd": "battery", "level": 4, "plugged": "none", "powerSave": True}),
    (1, {"cmd": "battery", "level": 80, "plugged": "ac", "powerSave": False}),
    (3, {"cmd": "rotate"}),
    (1, {"cmd": "posture", "value": "tabletop"}),
    (1, {"cmd": "posture", "value": "flat"}),
    (2, {"cmd": "qualifiers", "value": "+night"}),
    (1, {"cmd": "qualifiers", "value": "+notnight"}),
    (1, {"cmd": "qualifiers", "value": "+de-rDE"}),
    (1, {"cmd": "qualifiers", "value": "+ar-rEG"}),
    (2, {"cmd": "fontScale", "value": 2.0}),
    (1, {"cmd": "fontScale", "value": 1.0}),
    (1, {"cmd": "timezone", "value": "Pacific/Kiritimati"}),
    (1, {"cmd": "timezone", "value": "Pacific/Pago_Pago"}),
    (2, {"cmd": "recreate"}),
    (2, {"cmd": "kill"}),
    (3, {"cmd": "back"}),
    (1, {"cmd": "permissions", "policy": "deny", "reset": True}),
]


def run(sim: Simulator, rng: random.Random, steps: int, chaos_rate: float) -> tuple[list[dict], list]:
    done: list[dict] = []
    for i in range(steps):
        mark = sim.mark()
        if rng.random() < chaos_rate:
            weights, actions = zip(*CHAOS)
            step = dict(rng.choices(actions, weights)[0])
            args = {k: v for k, v in step.items() if k != "cmd"}
            try:
                sim.cmd(step["cmd"], **args)
            except SimulatorError as e:
                print(f"  {i}: {step['cmd']} refused: {e}")
                continue
        else:
            options = [label_of(n) for n in clickables(sim)]
            if not options:
                sim.back()
                done.append({"cmd": "back"})
                continue
            label = rng.choice(options)
            try:
                sim.tap(label)
            except SimulatorError:
                continue
            step = {"tap": label}
        done.append(step)
        sim.wait_still(1500)
        errors = sim.app_errors(mark)
        if errors:
            return done, errors
    return done, []


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apk")
    parser.add_argument("--seed", type=int, default=None)
    parser.add_argument("--steps", type=int, default=150)
    parser.add_argument("--chaos-rate", type=float, default=0.3, help="share of steps that are chaos")
    parser.add_argument("--out", default="build/chaos")
    parser.add_argument("--window", action="store_true")
    opts, extra = parser.parse_known_args()

    seed = opts.seed if opts.seed is not None else random.randrange(1 << 30)
    rng = random.Random(seed)
    print(f"seed {seed}")
    with Simulator([opts.apk], args=extra, window=opts.window) as sim:
        sim.permissions(policy="grant")
        sim.wait_still()
        steps, errors = run(sim, rng, opts.steps, opts.chaos_rate)
        if not errors:
            print(f"{len(steps)} steps, no app errors")
            return
        sim.screenshot(os.path.join(opts.out, f"broken-{seed}.png"))
        steps = [{"permissions": {"policy": "grant"}}, *steps, {"cmd": "wait", "until": "still"}]
        steps[-1]["expect"] = {"appErrors": 0}
        path = write_scenario(os.path.join(opts.out, f"repro-{seed}.yaml"), f"chaos-{seed}", steps)
        print(f"app error after {len(steps) - 2} steps: {errors[0]}")
        print(f"repro: {path}")
        raise SystemExit(1)


if __name__ == "__main__":
    main()
