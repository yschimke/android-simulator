"""`android_simulator.host.allow`: the user's list of host devices the bridges may use, and the
Bluetooth bridge refusing one that is not on it."""

import contextlib
import io
import json
import os
import sys
import tempfile
import unittest
from pathlib import Path
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from android_simulator.host import allow  # noqa: E402
from android_simulator.host.bluetooth import rfcomm_transport  # noqa: E402


class HostAllowTest(unittest.TestCase):
    def setUp(self) -> None:
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.path = Path(tmp.name) / "conf" / "host-devices.json"
        env = mock.patch.dict(os.environ, {allow.ENV: str(self.path)})
        env.start()
        self.addCleanup(env.stop)

    def run_allow(self, *argv) -> str:
        out = io.StringIO()
        with contextlib.redirect_stdout(out), contextlib.redirect_stderr(io.StringIO()):
            allow.main(list(argv))
        return out.getvalue()

    def test_nothing_is_allowed_until_the_user_says(self):
        self.assertFalse(allow.Allowlist().allows_usb(0x05E3, 0x0761, None))
        self.assertFalse(allow.Allowlist().allows_bluetooth("A4:C1:38:00:5A:02"))
        self.assertIn("nothing", self.run_allow("--list"))

    def test_allow_list_and_revoke(self):
        self.run_allow("usb", "5e3:761")
        self.run_allow("bluetooth", "a4:c1:38:00:5a:02")
        self.run_allow("bluetooth", "a4:c1:38:00:5a:02")  # once on the list
        self.assertEqual(
            {"usb": [{"vendorId": "05E3", "productId": "0761"}], "bluetooth": ["A4:C1:38:00:5A:02"]},
            json.loads(self.path.read_text()),
        )
        listed = allow.Allowlist()
        self.assertTrue(listed.allows_usb(0x05E3, 0x0761, "anything"))
        self.assertTrue(listed.allows_bluetooth("A4:C1:38:00:5A:02"))
        self.assertIn("usb 05E3:0761", self.run_allow("--list"))
        self.run_allow("--revoke", "bluetooth", "A4:C1:38:00:5A:02")
        self.assertFalse(allow.Allowlist().allows_bluetooth("A4:C1:38:00:5A:02"))

    def test_the_bluetooth_bridge_refuses_a_device_not_allowed(self):
        with self.assertRaises(SystemExit) as refused:
            rfcomm_transport("A4:C1:38:00:5A:02", 3)
        self.assertIn("android_simulator.host.allow bluetooth A4:C1:38:00:5A:02", str(refused.exception))


if __name__ == "__main__":
    unittest.main()
