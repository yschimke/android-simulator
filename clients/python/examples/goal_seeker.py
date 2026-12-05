"""Idea 5: a player that tries to reach a goal screen, and reports where it got stuck.

Give it a goal (a label that shows once it has arrived: "Home", "Your library") and it plays the
app: on each screen it scores the clickable labels, taps the best one it has not tried from that
screen, types into empty text fields, and backs off a screen when every choice there is spent. The
policy is a function, so the heuristic here can be replaced by a model's choice (an agent with the
`simulator_*` MCP tools is the same loop with a smarter `choose`).

What comes out is the interesting part: the path that worked as a `--scenario` file to replay, or,
when it gives up, the screen it was stuck on, with a screenshot. Onboarding that a determined but
simple player cannot get through is worth a look.

    python3 examples/goal_seeker.py app-debug.apk --goal "Home" --out build/goal
    android-simulator app-debug.apk --scenario build/goal/path.yaml
"""

from __future__ import annotations

import argparse
import os
import re
from typing import Callable

from _proto import Simulator, SimulatorError, clickables, label_of, screen_key, write_scenario

FORWARD = re.compile(
    r"\b(next|continue|get started|start|skip|done|ok|allow|accept|agree|got it|let'?s go|"
    r"not now|maybe later|no thanks|close|finish|open|sign in as guest|try)\b",
    re.I,
)
AVOID = re.compile(r"\b(buy|purchase|pay|subscribe|delete|sign out|log out|privacy|terms|help)\b", re.I)
FILLERS = {"email": "sim@example.com", "password": "Simulator-123", "name": "Sim Ulator"}

Choose = Callable[[str, list[dict], set[str]], "str | None"]


def heuristic(goal: str, nodes: list[dict], tried: set[str]) -> str | None:
    """The best untried label: one naming the goal, then words that move on, then anything that
    isn't risky, preferring labels further down the screen (where the call to action sits)."""

    def score(node: dict) -> float:
        label = label_of(node) or ""
        bottom = (node.get("bounds") or [0, 0, 0, 0])[3]
        s = bottom / 10000
        if goal.lower() in label.lower():
            s += 100
        if FORWARD.search(label):
            s += 10
        if AVOID.search(label):
            s -= 50
        return s

    options = [n for n in nodes if label_of(n) not in tried]
    if not options:
        return None
    best = max(options, key=score)
    return label_of(best) if score(best) > -10 else None


def fill_fields(sim: Simulator, steps: list[dict]) -> None:
    for node in sim.nodes():
        cls = (node.get("cls") or "").lower()
        if "edittext" not in cls and "textfield" not in cls or node.get("text"):
            continue
        hint = (node.get("hint") or node.get("desc") or "").lower()
        value = next((v for k, v in FILLERS.items() if k in hint), "simulator")
        selector = {"resourceId": node["resourceId"]} if node.get("resourceId") else None
        if not selector:
            continue
        sim.tap(**selector)
        sim.type_text(value)
        steps += [{"tap": selector}, {"cmd": "text", "text": value}]


def seek(sim: Simulator, goal: str, choose: Choose, max_steps: int) -> tuple[bool, list[dict]]:
    steps: list[dict] = []
    tried: dict[str, set[str]] = {}
    for _ in range(max_steps):
        if sim.find(goal):
            return True, steps
        key = screen_key(sim)
        fill_fields(sim, steps)
        label = choose(goal, clickables(sim), tried.setdefault(key, set()))
        if label is None:
            print(f"  nothing left to try on {sim.activity()}; Back")
            sim.back()
            steps.append({"cmd": "back"})
            continue
        tried[key].add(label)
        print(f"  tap {label!r}")
        try:
            sim.tap(label)
            steps.append({"tap": label})
        except SimulatorError as e:
            print(f"  {e}")
    return bool(sim.find(goal)), steps


def main() -> None:
    parser = argparse.ArgumentParser(description=__doc__.splitlines()[0])
    parser.add_argument("apk")
    parser.add_argument("--goal", required=True)
    parser.add_argument("--out", default="build/goal")
    parser.add_argument("--max-steps", type=int, default=40)
    parser.add_argument("--window", action="store_true")
    opts, extra = parser.parse_known_args()

    with Simulator([opts.apk], args=extra, window=opts.window) as sim:
        sim.permissions(policy="grant")
        sim.wait_still()
        reached, steps = seek(sim, opts.goal, heuristic, opts.max_steps)
        shot = os.path.join(opts.out, "reached.png" if reached else "stuck.png")
        sim.screenshot(shot)
        if reached:
            steps.append({"waitFor": opts.goal, "snapshot": "goal"})
            path = write_scenario(
                os.path.join(opts.out, "path.yaml"),
                f"reach-{opts.goal}",
                [{"permissions": {"policy": "grant"}}, *steps],
            )
            print(f"reached {opts.goal!r} in {len(steps) - 1} steps: {path}")
        else:
            print(f"stuck after {len(steps)} steps on {sim.activity()}: {shot}")
            print("  shown:", sim.texts()[:20])
            raise SystemExit(1)


if __name__ == "__main__":
    main()
