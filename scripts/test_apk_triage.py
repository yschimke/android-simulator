"""Tests for apk_triage.py's reading of a run: the screen metrics, its arguments, the verdicts."""

from __future__ import annotations

import argparse
import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))

import apk_triage as triage  # noqa: E402

BLACK = b"\x00\x00\x00\xff"
WHITE = b"\xff\xff\xff\xff"


class ScreenMetricsTest(unittest.TestCase):
    def test_drawn_is_what_is_not_the_background_and_changed_is_against_the_last(self) -> None:
        before = [BLACK] * 90 + [WHITE] * 10
        after = [BLACK] * 85 + [WHITE] * 15
        self.assertEqual(
            triage.screen_metrics(before, None), {"drawn": 0.1, "background": "#000000", "colours": 2}
        )
        self.assertEqual(triage.screen_metrics(after, before)["changed"], 0.05)

    def test_samples_take_every_grid_step_of_each_row(self) -> None:
        width, height = 16, 16
        rows = [bytes(range(4)) * width for _ in range(height)]
        self.assertEqual(len(triage.samples(rows, width, height)), (16 // triage.GRID) ** 2)


class ArgumentsTest(unittest.TestCase):
    def test_a_pref_is_the_prefs_set_command(self) -> None:
        self.assertEqual(
            triage.parse_pref("app.v2.playerprefs:Gdpr.IsGdprApplicable=0:int"),
            {
                "op": "set",
                "name": "app.v2.playerprefs",
                "key": "Gdpr.IsGdprApplicable",
                "value": "0",
                "type": "int",
            },
        )
        # A value may hold colons of its own: only a known type after the last one is a type.
        self.assertEqual(triage.parse_pref("p:url=https://x")["value"], "https://x")
        with self.assertRaises(argparse.ArgumentTypeError):
            triage.parse_pref("no-key")

    def test_a_tap_is_a_place_and_a_time(self) -> None:
        self.assertEqual(triage.parse_tap("540,1200@40"), (40.0, 540, 1200))
        with self.assertRaises(argparse.ArgumentTypeError):
            triage.parse_tap("540@40")


def shot(seconds: float, drawn: float, changed: float | None) -> dict:
    metrics = {"drawn": drawn, "background": "#000000", "colours": 2}
    if changed is not None:
        metrics["changed"] = changed
    return {"seconds": seconds, "file": f"t{seconds:g}s.png", "metrics": metrics}


class VerdictsTest(unittest.TestCase):
    def test_a_blank_frozen_screen_with_simulator_errors_says_so_first(self) -> None:
        report = {
            "ready_ms": 8000,
            "screenshots": [shot(10, 0.0, None), shot(30, 0.0, 0.0)],
            "errors": {"counts": {"simulator": 2, "network": 0, "app": 1}},
        }
        lines = triage.verdicts(report)
        self.assertTrue(lines[0].startswith("**Blank screen** at 30 s"), lines)
        self.assertIn("**The screen did not change** between screenshots.", lines)
        self.assertTrue(any(line.startswith("**2 simulator error(s):**") for line in lines), lines)

    def test_a_run_that_never_started_or_had_nothing_wrong(self) -> None:
        self.assertEqual(
            triage.verdicts({"failure": "timed out after 600s waiting for ready"}),
            ["**Did not start:** timed out after 600s waiting for ready"],
        )
        healthy = {
            "ready_ms": 5000,
            "screenshots": [shot(10, 0.2, None), shot(30, 0.2, 0.3)],
            "errors": {"counts": {"simulator": 0, "network": 0, "app": 0}},
        }
        self.assertEqual(len(triage.verdicts(healthy)), 1)
        self.assertTrue(triage.verdicts(healthy)[0].startswith("Nothing stood out"))

    def test_the_markdown_lists_the_screens_and_the_errors(self) -> None:
        report = {
            "apk": "game.apk",
            "log": "build/triage/game/log.txt",
            "ready_ms": 8000,
            "seconds": 30,
            "exited": 0,
            "screenshots": [shot(10, 0.02, None)],
            "errors": {
                "counts": {"simulator": 1},
                "errors": [
                    {"source": "simulator", "area": "dlopen", "message": "a|b", "count": 2}
                ],
            },
        }
        text = triage.markdown(report)
        self.assertIn("| 10 | 2.0% |  | 2 | `t10s.png` |", text)
        self.assertIn("| simulator | dlopen | a\\|b | 2 |", text)


if __name__ == "__main__":
    unittest.main()
