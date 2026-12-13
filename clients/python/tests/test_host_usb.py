"""`android_simulator.host.usb`: a mounted USB drive found through a fake sysfs, mount table and
/dev/disk, and plugged into (then out of) a recorded simulator as the host's drive comes and goes."""

import os
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import contextlib  # noqa: E402
import io  # noqa: E402
import json  # noqa: E402
from unittest import mock  # noqa: E402

from android_simulator.host.allow import Allowlist  # noqa: E402
from android_simulator.host.fake import FakeUsbHost  # noqa: E402
from android_simulator.host.usb import DrivePassthrough, android_uuid, find_drives  # noqa: E402


class RecordedSim:
    def __init__(self) -> None:
        self.commands = []

    def cmd(self, name, **args):
        self.commands.append((name, args))
        return {}


class HostUsbTest(unittest.TestCase):
    def setUp(self) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.host = FakeUsbHost(Path(self.tmp.name))
        self.allowed = self.allow({"usb": [{"vendorId": "05E3", "productId": "0761"}]})

    def allow(self, entries) -> Allowlist:
        path = Path(self.tmp.name) / "host-devices.json"
        path.write_text(json.dumps(entries))
        return Allowlist(path)

    def tearDown(self) -> None:
        self.tmp.cleanup()

    def test_no_drive_until_it_is_mounted(self):
        self.assertEqual([], find_drives(**self.host.where()))

    def test_a_mounted_drive_has_its_ids_label_and_fat_serial(self):
        self.host.plug_in()
        drive = find_drives(**self.host.where())[0]
        self.assertEqual((0x05E3, 0x0761, "SWIM PRO", "sdb1"), (drive.vendor_id, drive.product_id, drive.product, drive.block))
        self.assertEqual(str(self.host.mount_dir), drive.mount)  # the space unescaped
        self.assertEqual("SWIM PRO", drive.label)
        self.assertEqual(
            {"op": "attach", "vendorId": "05E3", "productId": "0761", "manufacturer": "Genesys Logic",
             "product": "SWIM PRO", "serial": "000000001206",
             "storage": {"dir": str(self.host.mount_dir), "label": "SWIM PRO", "uuid": "1A2B-3C4D"}},
            drive.attach(),
        )

    def test_android_names_a_fat_serial_in_upper_case(self):
        self.assertEqual("1A2B-3C4D", android_uuid("1a2b-3c4d"))
        self.assertEqual("0b5f1f5e-8f6a-4a4e-9d55-1d2c3b4a5f60", android_uuid("0b5f1f5e-8f6a-4a4e-9d55-1d2c3b4a5f60"))
        self.assertIsNone(android_uuid(None))

    def test_plugging_and_unplugging_on_the_host_does_so_on_the_phone(self):
        sim = RecordedSim()
        passthrough = DrivePassthrough(sim, 0x05E3, 0x0761, self.allowed, **self.host.where())
        passthrough.sync()
        self.assertEqual([], sim.commands)
        self.host.plug_in()
        passthrough.sync()
        passthrough.sync()  # no change, no command
        self.assertEqual(["attach"], [a["op"] for _, a in sim.commands])
        self.host.unplug()
        passthrough.sync()
        self.assertEqual(
            [("usb", "attach"), ("usb", "detach")], [(n, a["op"]) for n, a in sim.commands]
        )
        self.assertEqual({"op": "detach", "vendorId": "05E3", "productId": "0761"}, sim.commands[1][1])

    def test_another_drive_is_left_alone(self):
        self.host.plug_in()
        sim = RecordedSim()
        DrivePassthrough(sim, 0x0781, 0x5581, self.allowed, **self.host.where()).sync()
        self.assertEqual([], sim.commands)

    def test_a_drive_the_user_has_not_allowed_stays_on_the_host(self):
        self.host.plug_in()
        sim = RecordedSim()
        passthrough = DrivePassthrough(sim, "05E3", "0761", self.allow({}), **self.host.where())
        said = io.StringIO()
        with contextlib.redirect_stderr(said):
            passthrough.sync()
            passthrough.sync()
        self.assertEqual([], sim.commands)
        self.assertEqual(1, said.getvalue().count("android_simulator.host.allow usb 05E3:0761"), said.getvalue())

    def test_allowing_a_drive_while_running_plugs_it_in(self):
        self.host.plug_in()
        path = Path(self.tmp.name) / "mine.json"
        sim = RecordedSim()
        with mock.patch.dict(os.environ, {"ANDROID_SIMULATOR_HOST_DEVICES": str(path)}):
            passthrough = DrivePassthrough(sim, "05E3", "0761", **self.host.where())
            with contextlib.redirect_stderr(io.StringIO()):
                passthrough.sync()
            self.assertEqual([], sim.commands)
            path.write_text(json.dumps({"usb": [{"vendorId": "05E3", "productId": "0761"}]}))
            with contextlib.redirect_stderr(io.StringIO()):
                passthrough.sync()
        self.assertEqual(["attach"], [a["op"] for _, a in sim.commands])

    def test_an_allowed_serial_is_that_drive_only(self):
        self.host.plug_in()
        sim = RecordedSim()
        other = self.allow({"usb": [{"vendorId": "05e3", "productId": "0761", "serial": "999"}]})
        with contextlib.redirect_stderr(io.StringIO()):
            DrivePassthrough(sim, "05E3", "0761", other, **self.host.where()).sync()
        self.assertEqual([], sim.commands)
        mine = self.allow({"usb": [{"vendorId": "05E3", "productId": "0761", "serial": "000000001206"}]})
        DrivePassthrough(sim, "05E3", "0761", mine, **self.host.where()).sync()
        self.assertEqual(["attach"], [a["op"] for _, a in sim.commands])

    def test_a_drive_behind_a_hub_is_the_drives_not_the_hubs(self):
        host = FakeUsbHost(Path(self.tmp.name) / "hub", behind_hub=True)
        host.plug_in()
        drives = find_drives(**host.where())
        self.assertEqual([("1-1.2", 0x0761, "SWIM PRO")], [(d.usb_path, d.product_id, d.product) for d in drives])

    def test_a_label_in_any_script_with_escapes(self):
        host = FakeUsbHost(Path(self.tmp.name) / "unicode")
        host.plug_in(label="音楽 Drive")  # udev: 音楽\\x20Drive
        self.assertEqual("音楽 Drive", find_drives(**host.where())[0].label)

    def test_no_drive_is_asked_for_by_default(self):
        with self.assertRaises(ValueError):
            DrivePassthrough(RecordedSim(), None, None, self.allowed)


if __name__ == "__main__":
    unittest.main()
