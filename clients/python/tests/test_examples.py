"""The prototypes in examples/ against tests/fake_simulator.py: each runs its loop over a scripted
screen without a JVM, and what it writes (scenarios, contact sheets) reads back."""

import json
import os
import random
import shutil
import sys
import tempfile
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
sys.path.insert(0, os.path.join(os.path.dirname(HERE), "examples"))

from android_simulator import Simulator  # noqa: E402

import _proto  # noqa: E402
import chaos_monkey  # noqa: E402
import datalayer_fuzz  # noqa: E402
import goal_seeker  # noqa: E402
import scenario_recorder  # noqa: E402
import screen_gallery  # noqa: E402

def read(path):
    with open(path) as f:
        return f.read()


FAKE = [sys.executable, "-I", os.path.join(HERE, "fake_simulator.py")]

SCREEN = [
    {"text": "Welcome", "bounds": [0, 0, 10, 10]},
    {"text": "Next", "bounds": [0, 80, 10, 90], "flags": ["clickable"]},
    {"text": "Buy now", "bounds": [0, 90, 10, 99], "flags": ["clickable"]},
    {"text": "Terms", "bounds": [0, 20, 10, 30], "flags": ["clickable"]},
]


class ExamplesTest(unittest.TestCase):
    def setUp(self):
        self.sim = Simulator(cli=FAKE, env={"FAKE_SCREEN": json.dumps(SCREEN)})
        self.sim.wait_ready(devices=1, timeout=20)
        self.out = tempfile.mkdtemp(prefix="sim-examples-")
        self.addCleanup(shutil.rmtree, self.out, True)

    def tearDown(self):
        self.sim.close()

    def test_clickables_are_labelled_clickable_nodes(self):
        self.assertEqual(["Next", "Buy now", "Terms"], [n["text"] for n in _proto.clickables(self.sim)])

    def test_the_heuristic_moves_on_and_avoids_spending(self):
        nodes = _proto.clickables(self.sim)
        self.assertEqual("Next", goal_seeker.heuristic("Home", nodes, set()))
        self.assertIsNone(goal_seeker.heuristic("Home", nodes, {"Next"}))  # Buy, Terms: risky
        self.assertEqual("Buy now", goal_seeker.heuristic("Buy", nodes, set()))

    def test_the_seeker_stops_when_the_goal_is_shown(self):
        reached, steps = goal_seeker.seek(self.sim, "Welcome", goal_seeker.heuristic, 5)
        self.assertTrue(reached)
        self.assertEqual([], steps)

    def test_the_seeker_gives_up_on_a_screen_that_never_changes(self):
        reached, steps = goal_seeker.seek(self.sim, "Home", goal_seeker.heuristic, 6)
        self.assertFalse(reached)
        self.assertIn({"tap": "Next"}, steps)
        self.assertNotIn({"tap": "Buy now"}, steps)

    def test_the_gallery_shoots_a_screen_that_taps_do_not_change_once(self):
        cells = screen_gallery.crawl(self.sim, self.out, max_screens=5, max_depth=2)
        self.assertEqual(1, len(cells))
        self.assertTrue(os.path.exists(os.path.join(self.out, cells[0]["image"])))
        page = _proto.write_contact_sheet(os.path.join(self.out, "index.html"), "t", cells)
        self.assertIn(cells[0]["image"], read(page))

    def test_chaos_runs_its_steps_and_every_step_is_a_scenario_step(self):
        steps, errors = chaos_monkey.run(self.sim, random.Random(1), 12, 0.5)
        self.assertEqual([], errors)
        self.assertTrue(steps)
        for step in steps:
            self.assertTrue("tap" in step or "cmd" in step, step)

    def test_a_scenario_is_json_per_step(self):
        path = _proto.write_scenario(
            os.path.join(self.out, "s.yaml"), "s", [{"tap": "Next"}, {"cmd": "back"}]
        )
        lines = read(path).splitlines()
        self.assertEqual('name: "s"', lines[0])
        self.assertEqual({"tap": "Next"}, json.loads(lines[2][4:]))
        try:
            import yaml
        except ImportError:
            return
        self.assertEqual([{"tap": "Next"}, {"cmd": "back"}], yaml.safe_load(read(path))["steps"])

    def test_the_recorder_waits_for_what_appeared(self):
        self.assertEqual("Dark theme", scenario_recorder.appeared(["Settings"], ["Settings", "Dark theme", "42"]))
        self.assertIsNone(scenario_recorder.appeared(["A"], ["A", "7"]))

    def test_fuzz_mutations_keep_to_the_payload_forms(self):
        rng = random.Random(4)
        for _ in range(50):
            payload = datalayer_fuzz.payload(rng, {"/sync": {"count": 1}})
            self.assertEqual(1, len(payload))
            self.assertIn(next(iter(payload)), ("dataMap", "data", "text"))


if __name__ == "__main__":
    unittest.main()
