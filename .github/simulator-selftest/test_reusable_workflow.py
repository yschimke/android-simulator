"""The reusable simulator-tests workflow's self-test (ci.yml, job `reusable-workflow`): run inside
that workflow at HEAD, against samples/adaptive, with the in-repo client and a CLI built from source.

A deliberate failure runs in a sub-run, so the job stays green while proving its evidence lands:
the sub-run must fail, leave a real screenshot, UI tree, logcat and stderr tail, and the report must
list the failure with its screenshot. The evidence is copied into $SIM_ARTIFACTS/selftest so the
run's artifact shows it. Locally:

    SIM_CLI=simulator/cli/build/install/android-simulator/bin/android-simulator \\
    COMPOSE_PREVIEW_SIMULATOR_JAVA=<jdk 21> PYTHONPATH=clients/python \\
      python3 -m unittest discover -s .github/simulator-selftest -v
"""

import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from xml.etree import ElementTree

import android_simulator
from android_simulator import Simulator
from android_simulator.testing import SimulatorTestCase, artifacts_dir

HERE = os.path.dirname(os.path.abspath(__file__))
ROOT = os.path.dirname(os.path.dirname(HERE))
APK = os.environ.get(
    "SELFTEST_APK", os.path.join(ROOT, "samples/adaptive/build/outputs/apk/debug/adaptive-debug.apk")
)
REPORT = os.path.join(os.path.dirname(android_simulator.__file__), "report.py")


class PassingTest(SimulatorTestCase):
    def setUp(self):
        self.sim = Simulator([APK])
        self.sim.wait_ready()

    def tearDown(self):
        self.sim.close()

    def test_the_sample_shows_its_inbox(self):
        self.sim.wait_for("Inbox", timeout=60)


class FailureEvidenceTest(unittest.TestCase):
    def test_a_failing_test_leaves_its_evidence_and_the_report_lists_it(self):
        work = tempfile.mkdtemp(prefix="selftest-")
        self.addCleanup(shutil.rmtree, work, True)
        artifacts = os.path.join(work, "artifacts")
        env = {
            **os.environ,
            "SIM_ARTIFACTS": artifacts,
            "SIM_JUNIT": os.path.join(work, "junit", "unittest.xml"),
            "SELFTEST_APK": APK,
            "SELFTEST_LOG": os.path.join(work, "sim.log"),
        }
        run = subprocess.run(
            [sys.executable, "-m", "android_simulator.testing", "discover", "-s", HERE, "-p", "failing_case.py"],
            env=env,
            capture_output=True,
            text=True,
            timeout=900,
        )
        print(run.stderr[-3000:], file=sys.stderr)
        self.assertEqual(1, run.returncode, "the deliberate failure must fail its sub-run")
        self.assertIn("A label the sample never shows", run.stderr)

        base = os.path.join(artifacts, "failing_case.FailingCase.test_a_label_that_is_not_there")
        with open(base + ".png", "rb") as f:
            png = f.read()
        self.assertEqual(b"\x89PNG", png[:4])
        self.assertGreater(len(png), 1000, "a real screen, not an empty image")
        with open(base + ".nodes.json") as f:
            self.assertIn("Inbox", json.dumps(json.load(f)))
        for suffix in (".logcat.txt", ".stderr.txt", ".error.txt", ".events.json"):
            self.assertTrue(os.path.getsize(base + suffix) > 0, suffix)

        failures = ElementTree.parse(env["SIM_JUNIT"]).getroot().get("errors")
        self.assertEqual("1", failures)

        summary = os.path.join(work, "summary.md")
        report = subprocess.run(
            [sys.executable, REPORT, "--scan", os.path.join(work, "junit"), "--artifacts", artifacts,
             "--job-status", "failure", "--artifact-url", "https://example.invalid/run"],
            env={**env, "GITHUB_STEP_SUMMARY": summary, "GITHUB_OUTPUT": os.path.join(work, "out")},
            capture_output=True,
            text=True,
            timeout=60,
        )
        self.assertEqual(0, report.returncode, report.stderr)
        with open(summary) as f:
            text = f.read()
        self.assertIn("`failing_case.FailingCase.test_a_label_that_is_not_there.png`", text)
        self.assertIn("1 failed", text)
        self.assertIn("::error ", report.stdout)

        # Into this run's artifact, without the sub-run's JUnit XML (its failure is intended).
        shutil.copytree(artifacts, os.path.join(artifacts_dir(), "selftest"), dirs_exist_ok=True)
        shutil.copy(summary, os.path.join(artifacts_dir(), "selftest", "summary.md"))


if __name__ == "__main__":
    unittest.main()
