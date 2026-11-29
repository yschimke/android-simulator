"""`Browser` against tests/fake_simulator.py in each `--browser` mode, `type_text(replace=True)`,
and an `RfcommPeer` answering the app's socket writes."""

import json
import os
import sys
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))

from android_simulator import RfcommPeer, Simulator, SimulatorError  # noqa: E402

FAKE = [sys.executable, "-I", os.path.join(HERE, "fake_simulator.py")]

LOGIN_PAGE = [
    {"text": "Home Assistant", "bounds": [0, 0, 10, 10]},
    {"resourceId": "username", "desc": "Username", "cls": "EditText", "bounds": [0, 20, 10, 30]},
    {"resourceId": "password", "desc": "Password", "cls": "EditText", "bounds": [0, 40, 10, 50]},
    {"text": "Log in", "cls": "Button", "bounds": [0, 60, 10, 70]},
]


def start(mode, screen=(), **env):
    sim = Simulator(
        cli=FAKE,
        browser=None if mode == "default" else mode,
        env={"FAKE_SCREEN": json.dumps(list(screen)), "FAKE_BROWSER": mode, **env},
    )
    sim.wait_ready(devices=1, timeout=20)
    return sim


def log(sim, name):
    return [c for c in sim.cmd("log")["log"] if c["cmd"] == name]


class BrowserTest(unittest.TestCase):
    def test_the_browser_mode_is_a_launch_flag(self):
        sim = start("script")
        try:
            argv = sim.cmd("argv")["argv"]
            self.assertEqual("script", argv[argv.index("--browser") + 1])
        finally:
            sim.close()

    def test_without_a_browser_none_is_available(self):
        sim = start("none")
        try:
            browser = sim.browser()
            self.assertEqual("none", browser.mode)
            self.assertFalse(browser.available())
            self.assertIn("handed off", browser.reason)
        finally:
            sim.close()

    def test_a_device_browser_without_chromium_is_not_available(self):
        sim = start("device", FAKE_BROWSER_AVAILABLE="0")
        try:
            browser = sim.browser()
            self.assertFalse(browser.available())
            self.assertEqual("no Chromium", browser.reason)
        finally:
            sim.close()

    def test_start_asks_the_device_browser_for_its_engine_now(self):
        sim = start("device")
        try:
            self.assertTrue(sim.browser().available(start=True))
            self.assertEqual(True, log(sim, "browser")[-1].get("start"))
        finally:
            sim.close()

    def test_a_host_browser_that_failed_to_start_is_not_available(self):
        sim = start("host")
        try:
            browser = sim.browser()
            self.assertTrue(browser.available())
            sim.cmd("fakeEmit", events=[
                {"event": "browser", "mode": "host", "op": "error", "error": "no Chromium found"},
            ])
            self.assertFalse(browser.available())
            self.assertEqual("no Chromium found", browser.reason)
        finally:
            sim.close()

    def test_script_mode_waits_for_the_page_and_answers_or_cancels_it(self):
        sim = start("script")
        try:
            browser = sim.browser()
            mark = sim.mark()
            sim.cmd("fakeEmit", events=[
                {"event": "browser", "mode": "script", "op": "open", "waiting": True, "id": 3,
                 "url": "http://10.0.2.2:8123/auth/authorize?state=s", "customTab": True},
            ])
            page = browser.wait_open(since=mark)
            self.assertEqual(3, page["id"])
            self.assertEqual("return", browser.answer("rcha://auth-callback?code=c", page=page["id"])["answer"])
            self.assertEqual("closed", browser.cancel()["answer"])
            sent = log(sim, "browser")
            self.assertEqual({"cmd": "browser", "url": "rcha://auth-callback?code=c", "answer": 3}, sent[-2])
            self.assertEqual({"cmd": "browser", "cancel": True}, sent[-1])
            sim.cmd("fakeEmit", events=[
                {"event": "browser", "mode": "script", "op": "return", "id": 3, "to": "rcha://x"},
            ])
            self.assertEqual("rcha://x", browser.wait_return(since=mark)["to"])
            with self.assertRaises(SimulatorError):
                browser.wait_closed(since=mark, timeout=0.2)
        finally:
            sim.close()

    def test_host_mode_works_the_tab_through_the_clis_browser_command(self):
        sim = start("host")
        try:
            browser = sim.browser()
            browser.fill("input[name=username]", "restore", tab=2, timeout=5)
            browser.click("text=Log in")
            self.assertTrue(browser.wait(url="auth-callback"))
            self.assertEqual(42, browser.eval("6 * 7"))
            browser.close()
            ops = [{k: v for k, v in c.items() if k != "cmd"} for c in log(sim, "browser")]
            self.assertEqual(
                [
                    {"op": "fill", "selector": "input[name=username]", "value": "restore", "timeoutMs": 5000, "tab": 2},
                    {"op": "click", "selector": "text=Log in", "timeoutMs": 10000},
                    {"op": "wait", "url": "auth-callback", "timeoutMs": 10000},
                    {"op": "eval", "expression": "6 * 7"},
                    {"op": "close"},
                ],
                [o for o in ops if o.get("op") not in (None, "state")],
            )
        finally:
            sim.close()

    def test_device_mode_taps_and_types_into_the_pages_nodes(self):
        sim = start("device", LOGIN_PAGE)
        try:
            browser = sim.browser()
            browser.fill("#username", "restore")
            browser.click("text=Log in")
            self.assertTrue(browser.wait(url="auth/authorize", timeout=1))
            self.assertTrue(browser.wait("#password", timeout=1))
            self.assertFalse(browser.wait("#otp", timeout=0.1))
            taps = sim.cmd("taps")["taps"]
            self.assertEqual(["username", None], [t.get("resourceId") for t in taps])
            self.assertEqual("Log in", taps[1]["text"])
            self.assertEqual([{"cmd": "text", "text": "restore", "replace": True}], log(sim, "text"))
        finally:
            sim.close()


class TypeTextTest(unittest.TestCase):
    def test_replace_asks_the_simulator_to_empty_the_field_first(self):
        sim = start("none")
        try:
            sim.type_text("http://127.0.0.1:8123", replace=True)
            sim.type_text("more", display=1)
            self.assertEqual(
                [
                    {"cmd": "text", "text": "http://127.0.0.1:8123", "replace": True},
                    {"cmd": "text", "text": "more", "display": 1},
                ],
                log(sim, "text"),
            )
        finally:
            sim.close()


class RfcommPeerTest(unittest.TestCase):
    ADDRESS = "A4:C1:38:00:5A:02"
    OPENSWIM = "0000fef0-0000-1000-8000-00805f9b34fb"

    def setUp(self):
        self.sim = start("none")

    def tearDown(self):
        self.sim.close()

    def bluetooth(self):
        return self.sim.cmd("bluetooth", op="status")["calls"]

    def test_it_connects_offering_its_services(self):
        headset = RfcommPeer(self.sim, self.ADDRESS.lower(), "Pool Phones", uuids=[self.OPENSWIM.upper()], battery=70)
        headset.connect()
        self.assertEqual(
            {"op": "connect", "address": self.ADDRESS, "name": "Pool Phones", "uuids": [self.OPENSWIM], "battery": 70},
            self.bluetooth()[0],
        )
        serial = RfcommPeer(self.sim, "00:11:22:33:44:55", "Serial", profiles=[], rfcomm=["1101"])
        serial.connect()
        connect = self.bluetooth()[2]  # after the first connect and its status
        self.assertEqual(([], ["1101"]), (connect["profiles"], connect["rfcomm"]))

    def test_it_answers_each_write_on_its_socket_in_order(self):
        headset = RfcommPeer(self.sim, self.ADDRESS, "Pool Phones", uuids=[self.OPENSWIM])
        answered = threading.Event()

        def answer(frame):
            if frame == b"\x03":
                answered.set()
            return [b"\xa5" + frame]

        headset.on_data(answer)
        mark = self.sim.mark()
        self.sim.cmd("fakeEmit", events=[
            {"event": "rfcomm", "op": "open", "address": self.ADDRESS, "uuid": self.OPENSWIM, "socket": 4},
            {"event": "rfcomm", "op": "write", "address": self.ADDRESS, "socket": 4, "value": "01"},
            {"event": "rfcomm", "op": "write", "address": "00:00:00:00:00:01", "socket": 9, "value": "ff"},
            {"event": "rfcomm", "op": "write", "address": self.ADDRESS, "socket": 4, "value": "02"},
            {"event": "rfcomm", "op": "write", "address": self.ADDRESS, "socket": 4, "value": "03"},
        ])
        self.assertEqual(4, headset.wait_open(since=mark))
        self.assertTrue(answered.wait(5))
        deadline = time.time() + 5
        while time.time() < deadline:
            written = [c for c in self.bluetooth() if c.get("op") == "rfcomm"]
            if len(written) == 3:
                break
            time.sleep(0.05)
        self.assertEqual(["a501", "a502", "a503"], [c["value"] for c in written])
        self.assertEqual({4}, {c["socket"] for c in written})
        self.assertEqual([b"\x01", b"\x02", b"\x03"], headset.writes())
        self.assertEqual({4: self.OPENSWIM}, headset.sockets)

    def test_it_sends_closes_and_hears_the_close(self):
        headset = RfcommPeer(self.sim, self.ADDRESS, "Pool Phones")
        headset.send(b"\x01\x02")
        headset.send(b"\x03", socket=2)
        headset.close(2)
        calls = self.bluetooth()
        self.assertEqual({"op": "rfcomm", "address": self.ADDRESS, "value": "0102"}, calls[0])
        self.assertEqual(2, calls[1]["socket"])
        self.assertEqual({"op": "rfcommClose", "address": self.ADDRESS, "socket": 2}, calls[2])
        mark = self.sim.mark()
        self.sim.cmd("fakeEmit", events=[
            {"event": "rfcomm", "op": "close", "address": self.ADDRESS, "socket": 2},
        ])
        self.assertEqual(2, headset.wait_closed(2, since=mark)["socket"])


class PeerLifetimeTest(unittest.TestCase):
    def test_a_peers_worker_ends_with_its_session(self):
        workers = []
        for i in range(3):
            sim = start("none")
            headset = RfcommPeer(sim, f"A4:C1:38:00:5A:0{i}", f"Headset {i}")
            workers.append(headset._worker)
            self.assertTrue(headset._worker.is_alive())
            sim.close()
        for worker in workers:
            worker.join(5)
        self.assertEqual([], [w.name for w in workers if w.is_alive()])
        self.assertEqual(
            [], [t.name for t in threading.enumerate() if t.name.startswith("rfcomm-Headset")]
        )


if __name__ == "__main__":
    unittest.main()
