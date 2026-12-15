"""Tests for apk_triage.py's reading of a run: the screen metrics, its arguments, the verdicts."""

from __future__ import annotations

import argparse
import sys
import tempfile
import unittest
from unittest import mock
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

    def test_the_markdown_lists_the_service_calls_nothing_answered(self) -> None:
        report = {"apk": "game.apk", "log": "log.txt", "ready_ms": 8000, "exited": 0}
        self.assertNotIn("System services", triage.markdown(report))

        report["service_stubs"] = {"stubs": [], "methods": 0, "calls": 0, "services": 97}
        self.assertIn("None: no call reached an empty proxy (97 services watched).", triage.markdown(report))

        stub = {
            "service": "input",
            "interface": "android.hardware.input.IInputManager",
            "method": "getInputDeviceIds",
            "returns": "int[]",
            "count": 4,
        }
        many = [dict(stub, method=f"m{i}") for i in range(triage.STUBS_SHOWN + 2)]
        report["service_stubs"] = {"stubs": [stub] + many, "methods": len(many) + 1, "calls": 40}
        text = triage.markdown(report)
        self.assertIn("40 calls to 33 methods got a default", text)
        self.assertIn(
            "| input | android.hardware.input.IInputManager | getInputDeviceIds | int[] | 4 |", text
        )
        self.assertNotIn(f"| m{triage.STUBS_SHOWN} |", text)
        self.assertIn("3 more are in `report.json`.", text)

    def test_a_failure_after_start_is_a_verdict(self) -> None:
        report = {"ready_ms": 5000, "failure": "BrokenPipeError: [Errno 32] Broken pipe"}
        self.assertEqual(
            triage.verdicts(report)[0], "**Failed during the run:** BrokenPipeError: [Errno 32] Broken pipe"
        )


class FakeProcess:
    def __init__(self, exit_code: int | None) -> None:
        self.exit_code = exit_code

    def poll(self) -> int | None:
        return self.exit_code


class FakeSimulator:
    """Starts, then behaves as `script` says: the process's exit code and what `command` does."""

    def __init__(self, exit_code: int | None, command_error: Exception | None) -> None:
        self.process = FakeProcess(exit_code)
        self.command_error = command_error
        self.commands: list[str] = []

    def wait_for(self, *_args) -> dict:
        return {"event": "ready"}

    def command(self, name: str, **_kwargs) -> dict:
        self.commands.append(name)
        if self.command_error:
            raise self.command_error
        return {}

    def close(self) -> int:
        return self.process.exit_code or 0


class RunTest(unittest.TestCase):
    def run_with(self, fake: FakeSimulator, taps: list) -> dict:
        with tempfile.TemporaryDirectory() as out:
            args = argparse.Namespace(
                out=Path(out), java=None, cli=Path("android-simulator"), apk=Path("game.apk"), sdk=36,
                seconds=0, shots=[], pref=[], tap=taps, startup_timeout=1,
            )
            with mock.patch.object(triage.smoke, "Simulator", lambda *_a: fake):
                return triage.run(args)

    def test_no_tap_is_sent_to_a_simulator_that_has_exited(self) -> None:
        fake = FakeSimulator(exit_code=134, command_error=None)
        report = self.run_with(fake, [(0.0, 10, 10)])
        self.assertEqual(fake.commands, [])
        self.assertTrue(report["exited_early"])
        self.assertEqual(report["exited"], 134)

    def test_a_broken_pipe_mid_run_still_gives_a_report_that_fails(self) -> None:
        fake = FakeSimulator(exit_code=None, command_error=BrokenPipeError(32, "Broken pipe"))
        report = self.run_with(fake, [(0.0, 10, 10)])
        self.assertEqual(report["failure"], "BrokenPipeError: [Errno 32] Broken pipe")
        self.assertIn("**Failed during the run:**", triage.verdicts(report)[0])


if __name__ == "__main__":
    unittest.main()
