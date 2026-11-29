"""android_simulator.testing, its pytest plugin and report.py against tests/fake_simulator.py: a
failing test leaves its screenshot, UI tree, logcat, HAR, capture, stderr tail and error; a passing
one leaves nothing; a simulator that has exited still leaves what it can; the test's own failure is
never replaced; the JUnit XML and the job summary carry it all."""

import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import textwrap
import unittest
from unittest import mock
from xml.etree import ElementTree

HERE = os.path.dirname(os.path.abspath(__file__))
CLIENT = os.path.dirname(HERE)
sys.path.insert(0, CLIENT)

from android_simulator import Simulator  # noqa: E402
from android_simulator import report, testing  # noqa: E402

FAKE = [sys.executable, "-I", os.path.join(HERE, "fake_simulator.py")]
SCREEN = [{"text": "Hello", "bounds": [0, 0, 10, 10]}]


def start(log=None, env=None):
    sim = Simulator(cli=FAKE, log=log, env={"FAKE_SCREEN": json.dumps(SCREEN), **(env or {})})
    sim.wait_ready(devices=1, timeout=20)
    return sim


class ArtifactsTest(unittest.TestCase):
    def setUp(self):
        self.dir = tempfile.mkdtemp(prefix="sim-artifacts-")
        self.addCleanup(shutil.rmtree, self.dir, True)
        patcher = mock.patch.dict(os.environ, {"SIM_ARTIFACTS": self.dir})
        patcher.start()
        self.addCleanup(patcher.stop)

    def files(self):
        out = []
        for directory, _, names in os.walk(self.dir):
            out += [os.path.relpath(os.path.join(directory, n), self.dir) for n in names]
        return sorted(out)


class SaveFailureTest(ArtifactsTest):
    def test_defaults_to_build_simulator_artifacts(self):
        with mock.patch.dict(os.environ, {"SIM_ARTIFACTS": ""}):
            self.assertEqual(os.path.abspath("build/simulator/artifacts"), testing.artifacts_dir())
        self.assertEqual(self.dir, testing.artifacts_dir())

    def test_names_are_file_names(self):
        self.assertEqual(
            "tests_test_x.py_TestA_test_b_1", testing.artifact_name("tests/test_x.py::TestA::test_b[1]")
        )

    def test_a_live_simulator_leaves_screen_tree_logcat_stderr_events_and_error(self):
        log = os.path.join(self.dir, "sim.log")
        sim = start(log=log, env={"FAKE_RECORDING": "1"})
        self.addCleanup(sim.close)
        written = testing.save_failure(sim, "pkg.Test.test_it", AssertionError("boom"))
        names = sorted(os.path.basename(p) for p in written)
        self.assertEqual(
            [
                "pkg.Test.test_it." + s
                for s in ("error.txt", "events.json", "har", "logcat.txt", "nodes.json", "png", "stderr.txt")
            ],
            names,
        )
        base = os.path.join(self.dir, "pkg.Test.test_it")
        with open(base + ".png", "rb") as f:
            self.assertEqual(b"\x89PNG", f.read(4))
        with open(base + ".nodes.json") as f:
            self.assertIn("Hello", json.dumps(json.load(f)))
        with open(base + ".error.txt") as f:
            self.assertIn("AssertionError: boom", f.read())
        with open(base + ".logcat.txt") as f:
            self.assertIn("Fake: two", f.read())
        with open(base + ".stderr.txt") as f:
            self.assertIn("fake simulator stderr", f.read())

    def test_no_har_unless_the_inspector_recorded(self):
        sim = start()
        self.addCleanup(sim.close)
        written = testing.save_failure(sim, "t", "failed")
        self.assertFalse([p for p in written if p.endswith(".har")])

    def test_an_exited_simulator_still_leaves_error_events_and_stderr(self):
        log = os.path.join(self.dir, "sim.log")
        sim = start(log=log)
        self.addCleanup(sim.close)
        with self.assertRaises(Exception):
            sim.cmd("exit", timeout=5)
        sim.process.wait(timeout=10)
        written = testing.save_failure(sim, "t", RuntimeError("gone"))
        self.assertEqual(
            ["t.error.txt", "t.events.json", "t.stderr.txt"], sorted(os.path.basename(p) for p in written)
        )

    def test_never_raises(self):
        class Broken:
            process = None
            events = property(lambda self: 1 / 0)

        self.assertEqual([], testing.save_failure(Broken(), "t"))

    def test_capture_network_keeps_the_pcap_of_a_failure_and_drops_a_pass(self):
        with mock.patch.dict(os.environ, {"SIM_CAPTURE_NETWORK": "1"}):
            failing, passing = start(), start()
        argv_dir = os.path.join(self.dir, "network")
        self.assertTrue(failing.pcap_path.startswith(argv_dir))
        testing.save_failure(failing, "t")
        failing.close()
        passing.close()
        self.assertIn("t.pcapng", self.files())
        self.assertEqual([], os.listdir(argv_dir))


def _suite(*cases):
    return unittest.TestSuite(unittest.defaultTestLoader.loadTestsFromTestCase(c) for c in cases)


class UnittestMixinTest(ArtifactsTest):
    def run_cases(self, *cases):
        stream = io.StringIO()
        junit = os.path.join(self.dir, "junit", "unittest.xml")
        result = testing.JUnitTestRunner(stream=stream, junit=junit).run(_suite(*cases))
        return result, ElementTree.parse(junit).getroot()

    def test_failures_and_errors_save_evidence_and_keep_their_own_exception(self):
        class Cases(testing.SimulatorTestCase):
            def setUp(self):
                self.sim = start()

            def tearDown(self):
                self.sim.close()

            def test_fails(self):
                self.assertEqual(1, 2)

            def test_errors(self):
                raise KeyError("missing")

            def test_passes(self):
                pass

            @unittest.skip("not today")
            def test_skipped(self):
                raise AssertionError("never runs")

            @unittest.expectedFailure
            def test_expected(self):
                self.assertTrue(False)

        result, xml = self.run_cases(Cases)
        self.assertEqual(1, len(result.failures))
        self.assertIn("AssertionError: 1 != 2", result.failures[0][1])
        self.assertEqual(1, len(result.errors))
        self.assertIn("KeyError: 'missing'", result.errors[0][1])
        self.assertEqual(1, len(result.skipped))
        self.assertEqual(1, len(result.expectedFailures))
        pngs = [f for f in self.files() if f.endswith(".png")]
        self.assertEqual(2, len(pngs))
        self.assertTrue(all("test_errors" in p or "test_fails" in p for p in pngs))
        self.assertEqual("5", xml.get("tests"))
        self.assertEqual("1", xml.get("failures"))
        self.assertEqual("1", xml.get("errors"))
        self.assertEqual("1", xml.get("skipped"))
        failing = [c for c in xml.iter("testcase") if c.get("name") == "test_fails"][0]
        shots = [p.get("value") for p in failing.iter("property") if p.get("name") == "screenshot"]
        self.assertEqual(1, len(shots))
        self.assertTrue(shots[0].endswith("test_fails.png"))

    def test_a_failing_set_up_saves_evidence_when_the_session_started(self):
        class Cases(testing.SimulatorTestCase):
            def setUp(self):
                self.sim = start()
                self.addCleanup(self.sim.close)
                self.sim.cmd("fail")

            def test_never_runs(self):
                pass

        result, _ = self.run_cases(Cases)
        self.assertEqual(1, len(result.errors))
        self.assertIn("SimulatorError", result.errors[0][1])
        self.assertEqual(1, len([f for f in self.files() if f.endswith(".png")]))

    def test_async_tests_are_awaited_and_their_failures_save_evidence(self):
        class Cases(testing.CaptureOnFailure, unittest.IsolatedAsyncioTestCase):
            async def asyncSetUp(self):
                self.sim = start()

            async def asyncTearDown(self):
                self.sim.close()

            async def test_fails(self):
                raise AssertionError("async failure")

            async def test_passes(self):
                pass

        result, _ = self.run_cases(Cases)
        # Not "1 test, 0 failures, coroutine was never awaited": the body ran and failed.
        self.assertEqual(1, len(result.failures))
        self.assertIn("async failure", result.failures[0][1])
        self.assertEqual(0, len(result.errors))
        pngs = [f for f in self.files() if f.endswith(".png")]
        self.assertEqual(1, len(pngs))
        self.assertIn("test_fails", pngs[0])

    def test_no_session_no_evidence(self):
        class Cases(testing.SimulatorTestCase):
            def test_fails(self):
                self.fail("no simulator here")

        result, _ = self.run_cases(Cases)
        self.assertEqual(1, len(result.failures))
        self.assertEqual(["junit/unittest.xml"], self.files())

    def test_the_module_runs_like_python_m_unittest(self):
        tests = os.path.join(self.dir, "suite")
        os.makedirs(tests)
        with open(os.path.join(tests, "test_one.py"), "w") as f:
            f.write("import unittest\nclass T(unittest.TestCase):\n    def test_ok(self): pass\n")
        env = {**os.environ, "PYTHONPATH": CLIENT, "SIM_JUNIT": os.path.join(self.dir, "out.xml")}
        run = subprocess.run(
            [sys.executable, "-m", "android_simulator.testing", "discover", "-s", tests],
            env=env,
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(0, run.returncode, run.stderr)
        self.assertEqual("1", ElementTree.parse(env["SIM_JUNIT"]).getroot().get("tests"))


try:
    import pytest  # noqa: F401

    HAVE_PYTEST = True
except ImportError:
    HAVE_PYTEST = False


@unittest.skipUnless(HAVE_PYTEST, "pytest is not installed")
class PytestPluginTest(ArtifactsTest):
    def test_a_failing_test_with_a_simulator_fixture_saves_evidence(self):
        suite = os.path.join(self.dir, "suite")
        os.makedirs(suite)
        with open(os.path.join(suite, "conftest.py"), "w") as f:
            f.write(
                textwrap.dedent(
                    f"""
                    import json, sys
                    import pytest
                    from android_simulator import Simulator
                    pytest_plugins = ["android_simulator.pytest_plugin"]

                    @pytest.fixture
                    def sim():
                        s = Simulator(cli={FAKE!r}, env={{"FAKE_SCREEN": json.dumps({SCREEN!r})}})
                        s.wait_ready(devices=1, timeout=20)
                        yield s
                        s.close()
                    """
                )
            )
        with open(os.path.join(suite, "test_app.py"), "w") as f:
            f.write("def test_fails(sim):\n    assert sim.find('Nowhere')\n\ndef test_passes(sim):\n    pass\n")
        junit = os.path.join(self.dir, "junit", "pytest.xml")
        env = {**os.environ, "PYTHONPATH": CLIENT}
        run = subprocess.run(
            [sys.executable, "-m", "pytest", "-p", "no:cacheprovider", "-q", suite, f"--junitxml={junit}"],
            env=env,
            capture_output=True,
            text=True,
            timeout=120,
            cwd=self.dir,
        )
        self.assertEqual(1, run.returncode, run.stdout + run.stderr)
        self.assertIn("assert []", run.stdout)
        pngs = [f for f in self.files() if f.endswith(".png")]
        self.assertEqual(1, len(pngs), self.files())
        self.assertIn("test_fails", pngs[0])
        cases = report.read_cases(junit)
        failing = [c for c in cases if c["outcome"] == "failure"][0]
        self.assertTrue(failing["screenshots"][0].endswith(pngs[0]))


class ReportTest(ArtifactsTest):
    def test_summary_table_annotations_and_failed_count(self):
        os.makedirs(os.path.join(self.dir, "src"))
        test_file = os.path.join(self.dir, "src", "test_app.py")
        open(test_file, "w").close()
        shot = os.path.join(self.dir, "src.test_app.T.test_fails.png")
        open(shot, "wb").close()
        with open(os.path.join(self.dir, "src.test_app.T.test_fails.stderr.txt"), "w") as f:
            f.write("".join(f"line {i}\n" for i in range(100)))
        detail = f'Traceback (most recent call last):\n  File "{test_file}", line 7, in test_fails\nAssertionError: 1 != 2'
        testing.write_junit(
            [
                {"classname": "src.test_app.T", "name": "test_fails", "time": 1.5, "outcome": "failure",
                 "detail": detail, "artifacts": [shot]},
                {"classname": "src.test_app.T", "name": "test_ok", "time": 0.25, "outcome": "passed",
                 "detail": "", "artifacts": []},
            ],
            os.path.join(self.dir, "junit", "unittest.xml"),
        )
        summary = os.path.join(self.dir, "summary.md")
        output = os.path.join(self.dir, "output.txt")
        stdout = io.StringIO()
        with mock.patch.dict(os.environ, {"GITHUB_STEP_SUMMARY": summary, "GITHUB_OUTPUT": output}), \
                mock.patch("sys.stdout", stdout):
            report.main(["--artifacts", self.dir, "--artifact-url", "https://example/run/1",
                         "--job-status", "failure", "--root", self.dir])
        with open(summary) as f:
            text = f.read()
        self.assertIn("2 tests: 1 passed, 1 failed, 0 skipped.", text)
        self.assertIn("| `src.test_app.T.test_fails` | ❌ failure | 1.5s | `src.test_app.T.test_fails.png` |", text)
        self.assertIn("line 99", text)
        self.assertNotIn("line 50\n", text)
        self.assertIn("(https://example/run/1)", text)
        self.assertIn(
            "::error file=src/test_app.py,line=7,title=src.test_app.T.test_fails::AssertionError: 1 != 2",
            stdout.getvalue(),
        )
        with open(output) as f:
            self.assertEqual("failed-count=1\n", f.read())

    def test_screenshots_found_by_name_without_properties(self):
        open(os.path.join(self.dir, "com.example.AppTest.opens.png"), "wb").close()
        case = {"classname": "com.example.AppTest", "name": "opens", "screenshots": []}
        pngs = [os.path.join(self.dir, "com.example.AppTest.opens.png")]
        self.assertEqual("com.example.AppTest.opens.png", report.find_screenshot(case, pngs))

    def test_no_reports(self):
        markdown, annotations, failed = report.render([], self.dir, None, False, self.dir)
        self.assertIn("No JUnit XML report was found.", markdown)
        self.assertEqual(([], 0), (annotations, failed))


if __name__ == "__main__":
    unittest.main()
