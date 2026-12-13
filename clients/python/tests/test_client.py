"""The client against tests/fake_simulator.py: commands and replies, events, the UI helpers' label
resolution and index choice, error filtering, and a GATT peripheral answering writes."""

import json
import os
import shutil
import sys
import tempfile
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

from android_simulator import Characteristic, GattPeripheral, Simulator, SimulatorError  # noqa: E402

FAKE = [sys.executable, "-I", os.path.join(HERE, "fake_simulator.py")]

SCREEN = [
    {"text": "Sign in", "bounds": [0, 0, 10, 10]},
    {"text": "Sign in", "bounds": [0, 20, 10, 30], "flags": ["clickable"]},
    {"desc": "Settings", "bounds": [0, 40, 10, 50]},
    {"text": "Live demo server · ha-demo", "bounds": [0, 60, 10, 70]},
]


def start(screen=SCREEN):
    sim = Simulator(cli=FAKE, env={"FAKE_SCREEN": json.dumps(screen)})
    sim.wait_ready(devices=1, timeout=20)
    return sim


class ClientTest(unittest.TestCase):
    def setUp(self):
        self.sim = start()

    def tearDown(self):
        self.sim.close()

    def test_commands_answer_and_failures_raise(self):
        self.assertEqual(540, self.sim.cmd("info")["width"])
        with self.assertRaises(SimulatorError):
            self.sim.cmd("fail")
        self.assertFalse(self.sim.cmd("fail", check=False)["ok"])

    def test_network_inspector_helpers_send_http(self):
        self.assertTrue(self.sim.record_network()["recording"])
        self.assertEqual(200, self.sim.exchanges()[0]["code"])
        self.assertEqual({"id": 1, "redacted": True}, self.sim.exchange(1))
        out = tempfile.mkdtemp(prefix="sim-out-")
        self.addCleanup(shutil.rmtree, out, True)
        har, netlog = os.path.join(out, "n.har"), os.path.join(out, "n.json")
        self.assertEqual(har, self.sim.save_har(har))
        self.assertEqual(netlog, self.sim.save_netlog(netlog))
        self.assertTrue(self.sim.start_pcap(os.path.join(out, "n.pcapng"))["capturing"])
        self.assertEqual({"capturing": False, "stop": True, "summary": True}, self.sim.stop_pcap(True))
        replayed = self.sim.replay_network(
            os.path.join(out, "n.har"),
            miss="pass",
            ignore_query_params=["ts"],
            match_body=True,
        )
        self.assertEqual(os.path.join(out, "n.har"), replayed["replay"])
        self.assertEqual("pass", replayed["replayMiss"])
        self.assertEqual(["ts"], replayed["ignoreQueryParams"])
        self.assertTrue(replayed["matchBody"])
        routed = self.sim.set_network_routes(
            [
                {
                    "match": {"method": "GET", "url": "https://api.example.com/v1/feed*"},
                    "respond": {"status": 503, "delayMs": 2000},
                }
            ]
        )
        self.assertEqual(503, routed["routes"][0]["respond"]["status"])
        self.assertTrue(self.sim.clear_network_routes()["clearRoutes"])
        self.assertIsNone(self.sim.replay_network(None)["replay"])

    def test_labels_resolve_to_text_then_description_then_contained_text(self):
        self.assertEqual("Sign in", self.sim.find("Sign in")[0]["text"])
        self.assertEqual("Settings", self.sim.find("Settings")[0]["desc"])
        self.assertTrue(self.sim.find("Live demo server"))
        self.assertEqual([], self.sim.find("Nowhere"))

    def test_tap_index_chooses_among_matches_and_minus_one_is_the_last(self):
        self.sim.tap("Sign in", index=-1, settle=False)
        self.sim.tap("Settings", settle=False)
        taps = self.sim.cmd("taps")["taps"]
        self.assertEqual([20, 40], [t["bounds"][1] for t in taps])

    def test_display_reaches_every_command_a_helper_sends(self):
        self.sim.tap("Settings", scroll=True, display=1)
        self.sim.wait_for("Sign in", display=1)
        self.sim.key("DPAD_DOWN", display=1)
        self.sim.back(display=1)
        self.sim.activity(display=1)
        sent = self.sim.cmd("sent")["sent"]
        self.assertEqual(
            {"find", "tap", "wait", "key", "back", "info"}, {c["cmd"] for c in sent}
        )
        self.assertEqual([], [c for c in sent if c["display"] != 1])

    def test_scroll_to_swipes_on_its_display_and_leaves_others_alone(self):
        with self.assertRaises(SimulatorError):
            self.sim.scroll_to("Nowhere", max_swipes=1, display=1)
        self.sim.tap("Settings", settle=False)
        sent = self.sim.cmd("sent")["sent"]
        self.assertIn({"cmd": "swipe", "display": 1}, sent)
        self.assertIn({"cmd": "info", "display": 1}, sent)
        self.assertEqual({"cmd": "tap", "display": None}, sent[-1])

    def test_scroll_to_nudges_a_node_off_the_bottom_edge_before_a_tap(self):
        sim = start([{"text": "Vocal", "bounds": [243, 931, 298, 961]}, {"text": "Top", "bounds": [0, 0, 10, 10]}])
        try:
            sim.tap("Vocal", scroll=True, settle=False)
            sent = [c["cmd"] for c in sim.cmd("sent")["sent"]]
            self.assertEqual(1, sent.count("swipe"))
            tapped = sim.cmd("taps")["taps"][0]["bounds"]
            self.assertLessEqual((tapped[1] + tapped[3]) / 2, 960 * 0.9)
            sim.tap("Top", scroll=True, settle=False)
            self.assertEqual(1, [c["cmd"] for c in sim.cmd("sent")["sent"]].count("swipe"))
        finally:
            sim.close()

    def test_touchpad_sends_a_gesture_or_a_stroke(self):
        self.assertEqual(
            {"gesture": "swipe_forward", "display": 1},
            self.sim.touchpad("swipe_forward", display=1, settle=False),
        )
        self.assertEqual(
            {"x1": 660, "y1": 148, "x2": 880, "y2": 148},
            self.sim.touchpad(x1=660, y1=148, x2=880, y2=148, settle=False),
        )
        self.assertEqual(
            {"gesture": "swipe_forward", "durationMs": 300},
            self.sim.touchpad("swipe_forward", durationMs=300, settle=False),
        )

    def test_tap_of_nothing_says_what_is_shown(self):
        with self.assertRaises(SimulatorError) as raised:
            self.sim.tap("Nowhere", settle=False)
        self.assertIn("Settings", str(raised.exception))

    def test_events_wait_and_handlers_and_play_services_noise_is_not_an_app_error(self):
        seen = []
        self.sim.on("notification", seen.append)
        mark = self.sim.mark()
        noise = {
            "event": "error",
            "kind": "startService",
            "intent": {"action": "com.google.android.gms.measurement.START", "package": "com.google.android.gms"},
        }
        real = {"event": "error", "kind": "startActivity", "intent": {"action": "x.VIEW"}}
        self.sim.cmd("fakeEmit", events=[noise, real, {"event": "notification", "state": "posted", "key": "1"}])
        event = self.sim.wait_event("notification", since=mark, state="posted")
        self.assertEqual("1", event["key"])
        self.assertEqual([real], self.sim.app_errors(since=mark))
        deadline = time.time() + 5
        while not seen and time.time() < deadline:
            time.sleep(0.05)
        self.assertEqual("1", seen[0]["key"])

    def test_a_peripheral_answers_writes_with_notifications(self):
        rx, tx = "6e400002-b5a3-f393-e0a9-e50e24dcca9e", "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
        radio = GattPeripheral(
            self.sim,
            "c0:ff:ee:00:00:01",
            "Radio",
            services={"6e400001-b5a3-f393-e0a9-e50e24dcca9e": [Characteristic(rx, "write"), Characteristic(tx, "notify")]},
        )
        answered = threading.Event()
        radio.on_write(rx, lambda frame: (answered.set(), [b"\x05" + frame])[1], reply_on=tx)
        calls = radio.advertise()["calls"]
        self.assertEqual("C0:FF:EE:00:00:01", calls[0]["address"])
        self.assertEqual(rx, calls[0]["gatt"]["services"][0]["characteristics"][0]["uuid"])
        self.sim.cmd(
            "fakeEmit",
            events=[{"event": "gatt", "address": "C0:FF:EE:00:00:01", "op": "write", "uuid": rx, "value": "0102"}],
        )
        self.assertTrue(answered.wait(5))
        deadline = time.time() + 5
        while time.time() < deadline:
            calls = self.sim.cmd("bluetooth", op="status")["calls"]
            notified = [c for c in calls if c.get("op") == "notify"]
            if notified:
                break
            time.sleep(0.05)
        self.assertEqual("050102", notified[0]["value"])
        self.assertEqual([b"\x01\x02"], radio.writes(rx))


class StateTest(unittest.TestCase):
    def test_state_files_and_dicts_become_state_flags_and_a_dict_is_removed_on_close(self):
        fixture = {"bluetooth": [{"op": "connect", "address": "A4:C1:38:00:5A:02"}], "launch": {"launcher": True}}
        sim = Simulator(cli=FAKE, env={"FAKE_SCREEN": "[]"}, state=["base.yaml", fixture], args=["--launcher"])
        try:
            sim.wait_ready(devices=1, timeout=20)
            reply = sim.cmd("argv")
            argv = reply["argv"]
            self.assertEqual("base.yaml", argv[argv.index("--state") + 1])
            written = [a for i, a in enumerate(argv) if i and argv[i - 1] == "--state"][1]
            self.assertEqual(fixture, json.loads(open(written).read()))
            self.assertEqual("--launcher", argv[-1])
        finally:
            sim.close()
        self.assertFalse(os.path.exists(written))


class ExitTest(unittest.TestCase):
    def test_a_simulator_that_exits_fails_waiting_commands(self):
        sim = start()
        sim.cmd("quit", check=False)
        with self.assertRaises(SimulatorError):
            sim.cmd("info", timeout=5)
        sim.close()


if __name__ == "__main__":
    unittest.main()
