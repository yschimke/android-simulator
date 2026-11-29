"""A test that fails on purpose, run by test_reusable_workflow.py in a sub-run: its evidence
(screenshot, UI tree, logcat, stderr tail) must land in $SIM_ARTIFACTS. Not discovered on its own
(the self-test discovers `test_*.py`)."""

import os

from android_simulator import Simulator
from android_simulator.testing import SimulatorTestCase


class FailingCase(SimulatorTestCase):
    def setUp(self):
        self.sim = Simulator([os.environ["SELFTEST_APK"]], log=os.environ["SELFTEST_LOG"])
        self.sim.wait_ready()
        self.sim.wait_still()

    def tearDown(self):
        self.sim.close()

    def test_a_label_that_is_not_there(self):
        self.sim.wait_for("A label the sample never shows", timeout=2)
