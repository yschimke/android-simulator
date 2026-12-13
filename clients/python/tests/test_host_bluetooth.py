"""`android_simulator.host.bluetooth`: the app's RFCOMM sockets relayed to a stand-in headset on TCP,
as a real one would be over BlueZ, through a recorded simulator."""

import contextlib
import io
import json
import os
import socket
import sys
import tempfile
import threading
import time
import unittest
from unittest import mock

sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

from android_simulator.host.fake import TcpDevice  # noqa: E402
from android_simulator.host import bluetooth  # noqa: E402
from android_simulator.host.bluetooth import Recorder, RfcommPassthrough, full_uuid, tcp_transport  # noqa: E402

ADDRESS = "A4:C1:38:00:5A:02"


class RecordedSim:
    def __init__(self) -> None:
        self.handlers = {}
        self.commands = []
        self.changed = threading.Condition()

    def on(self, event, handler):
        self.handlers[event] = handler

    def emit(self, **event):
        self.handlers["rfcomm"](event)

    def cmd(self, _command, **args):
        with self.changed:
            self.commands.append((_command, args))
            self.changed.notify_all()
        return {}

    def wait_for(self, predicate, timeout=5.0):
        with self.changed:
            if not self.changed.wait_for(lambda: predicate(self.commands), timeout):
                raise AssertionError(f"timed out; commands: {self.commands}")


def replies(commands):
    return [bytes.fromhex(a["value"]) for n, a in commands if a.get("op") == "rfcomm"]


class HostBluetoothTest(unittest.TestCase):
    def start(self, delay=0.0, uuids=None, path=None):
        self.headset = TcpDevice(lambda data: b"ack:" + data, accept_delay=delay)
        self.addCleanup(self.headset.close)
        self.sim = RecordedSim()
        self.record = Recorder(path)
        self.relay = RfcommPassthrough(self.sim, ADDRESS.lower(), tcp_transport(self.headset.address),
                                       uuids, self.record).attach()

    def test_writes_before_the_device_accepts_are_sent_in_order(self):
        self.start(delay=0.3)
        self.sim.emit(op="open", address=ADDRESS, socket=1, uuid="0000fef0" + "-0000-1000-8000-00805f9b34fb")
        self.sim.emit(op="write", address=ADDRESS, socket=1, value="a55a01")
        self.sim.emit(op="write", address=ADDRESS, socket=1, value="02")
        self.sim.wait_for(lambda c: b"".join(replies(c)).replace(b"ack:", b"") == b"\xa5\x5a\x01\x02")
        self.assertEqual(b"\xa5\x5a\x01\x02", b"".join(self.headset.received))
        name, args = self.sim.commands[0]
        self.assertEqual(("bluetooth", ADDRESS, 1), (name, args["address"], args["socket"]))

    def test_a_write_while_the_queue_drains_waits_its_turn(self):
        self.start()
        draining = threading.Event()

        class SlowFirstSend:
            """The host socket, its first send (the queued write) slow: a new write comes meanwhile."""

            def __init__(self, sock):
                self.sock, self.first = sock, True

            def sendall(self, data):
                if self.first:
                    self.first = False
                    draining.set()
                    time.sleep(0.3)
                self.sock.sendall(data)

            def __getattr__(self, name):
                return getattr(self.sock, name)

        connect = tcp_transport(self.headset.address)
        self.relay.connect = lambda: SlowFirstSend(connect())
        self.sim.emit(op="open", address=ADDRESS, socket=1)
        self.sim.emit(op="write", address=ADDRESS, socket=1, value="01")  # queued: not connected yet
        self.assertTrue(draining.wait(5))
        self.sim.emit(op="write", address=ADDRESS, socket=1, value="02")  # during the drain
        self.sim.wait_for(lambda c: len(b"".join(replies(c)).replace(b"ack:", b"")) >= 2)
        self.assertEqual(b"\x01\x02", b"".join(self.headset.received))

    def test_the_bridge_listens_before_it_connects_the_device(self):
        self.start()

        class ConnectOpensASocket(RecordedSim):
            """The app opens its socket on the connection's broadcast, while `connect` runs."""

            def cmd(self, _command, **args):
                if args.get("op") == "connect":
                    self.emit(op="open", address=ADDRESS, socket=5)
                return super().cmd(_command, **args)

            def serve(self):
                pass

        sim = ConnectOpensASocket()
        with mock.patch("android_simulator.Simulator.peer", return_value=sim), \
                contextlib.redirect_stderr(io.StringIO()):
            bluetooth.main([ADDRESS, "--uuid", "fef0", "--transport", self.headset.address])
        self.assertTrue(self.headset.accepted.wait(5))  # the open was relayed

    def test_frames_are_kept_in_memory_only_when_asked_and_then_the_last_few(self):
        nothing = Recorder(None)
        nothing("app", 1, None, b"\x01")
        self.assertEqual(0, len(nothing.frames))
        last = Recorder(None, keep=2)
        for i in range(5):
            last("app", 1, None, bytes([i]))
        self.assertEqual(["03", "04"], [f["hex"] for f in last.frames])

    def test_a_device_that_stops_reading_does_not_hold_up_the_apps_close(self):
        self.start()
        stalled = TcpDevice(accept_delay=0)
        self.addCleanup(stalled.close)
        stalled._talk = lambda conn: None  # never reads: its receive buffer, then the relay's send, fill
        self.relay.connect = tcp_transport(stalled.address)
        self.relay.drain_timeout = 0.5  # the close gives up waiting for the writes to drain
        self.sim.emit(op="open", address=ADDRESS, socket=1)
        self.assertTrue(stalled.accepted.wait(5))
        done = threading.Event()

        def app():
            for _ in range(64):  # 64 × 64 KiB: well past both buffers
                self.sim.emit(op="write", address=ADDRESS, socket=1, value="00" * 65536)
            self.sim.emit(op="close", address=ADDRESS, socket=1)
            done.set()

        threading.Thread(target=app, daemon=True).start()
        self.assertTrue(done.wait(5), "the event thread was blocked by the device")
        self.assertNotIn(1, self.relay.links)
        # The close woke the link's writer from its blocked send: its thread ends.
        writer = next((t for t in threading.enumerate() if t.name == "rfcomm-1"), None)
        if writer is not None:
            writer.join(5)  # the drain timeout, then the shutdown wakes the blocked send
            self.assertFalse(writer.is_alive())

    def test_a_write_just_before_the_apps_close_still_reaches_the_device(self):
        self.start()
        connect = tcp_transport(self.headset.address)

        def slow_connect():
            time.sleep(0.3)  # the app writes and closes before the device is connected
            return connect()

        self.relay.connect = slow_connect
        self.sim.emit(op="open", address=ADDRESS, socket=1)
        self.sim.emit(op="write", address=ADDRESS, socket=1, value="a55a")
        self.sim.emit(op="close", address=ADDRESS, socket=1)
        deadline = time.time() + 5
        while not self.headset.received and time.time() < deadline:
            time.sleep(0.05)
        self.assertEqual(b"\xa5\x5a", b"".join(self.headset.received))
        conn = self.headset.connections[0]
        conn.settimeout(5)
        while conn.recv(10):  # then the relay hangs up
            pass
        self.assertNotIn("rfcommClose", [a.get("op") for _, a in self.sim.commands])  # the app closed first

    def test_each_socket_has_its_own_connection(self):
        self.start()
        self.sim.emit(op="open", address=ADDRESS, socket=1)
        self.sim.emit(op="open", address=ADDRESS, socket=2)
        self.sim.emit(op="write", address=ADDRESS, socket=1, value="01")
        self.sim.emit(op="write", address=ADDRESS, socket=2, value="02")
        self.sim.wait_for(lambda c: len(replies(c)) >= 2)
        by_socket = {a["socket"]: bytes.fromhex(a["value"]) for _, a in self.sim.commands if a.get("op") == "rfcomm"}
        self.assertEqual({1: b"ack:\x01", 2: b"ack:\x02"}, by_socket)

    def test_the_app_closing_hangs_up_on_the_device(self):
        self.start()
        self.sim.emit(op="open", address=ADDRESS, socket=1)
        self.sim.emit(op="write", address=ADDRESS, socket=1, value="01")
        self.sim.wait_for(lambda c: replies(c))
        self.sim.emit(op="close", address=ADDRESS, socket=1)
        conn = self.headset.connections[0]
        conn.settimeout(5)
        self.assertEqual(b"", conn.recv(10))  # the relay's end is closed
        self.assertNotIn("rfcommClose", [a.get("op") for _, a in self.sim.commands])

    def test_the_device_hanging_up_closes_the_apps_socket(self):
        self.start()
        self.sim.emit(op="open", address=ADDRESS, socket=7)
        self.assertTrue(self.headset.accepted.wait(5))
        self.headset.hang_up()
        self.sim.wait_for(lambda c: any(a.get("op") == "rfcommClose" for _, a in c))
        self.assertEqual({"op": "rfcommClose", "address": ADDRESS, "socket": 7}, self.sim.commands[-1][1])
        self.assertNotIn(7, self.relay.links)

    def test_a_device_that_refuses_closes_the_apps_socket(self):
        self.sim = RecordedSim()
        with socket.socket() as unused:
            unused.bind(("127.0.0.1", 0))
            port = unused.getsockname()[1]  # bound, never listening: connecting is refused
            RfcommPassthrough(self.sim, ADDRESS, tcp_transport(f"tcp:127.0.0.1:{port}")).attach()
            self.sim.emit(op="open", address=ADDRESS, socket=3)
            self.sim.wait_for(lambda c: c)
        self.assertEqual("rfcommClose", self.sim.commands[0][1]["op"])

    def test_other_devices_and_services_are_left_alone(self):
        self.start(uuids=["fef0"])
        self.sim.emit(op="open", address="00:11:22:33:44:55", socket=1)
        self.sim.emit(op="open", address=ADDRESS, socket=2, uuid=full_uuid("110b"))
        self.sim.emit(op="write", address=ADDRESS, socket=2, value="01")
        time.sleep(0.3)
        self.assertEqual({}, self.relay.links)
        self.assertEqual([], self.headset.connections)

    def test_the_recording_has_every_frame_both_ways(self):
        with tempfile.TemporaryDirectory() as tmp:
            path = os.path.join(tmp, "headset.jsonl")
            self.start(uuids=["fef0"], path=path)
            self.sim.emit(op="open", address=ADDRESS, socket=1, uuid="fef0")
            self.sim.emit(op="write", address=ADDRESS, socket=1, value="a55a")
            self.sim.wait_for(lambda c: replies(c))
            self.sim.emit(op="close", address=ADDRESS, socket=1)
            lines = [json.loads(l) for l in open(path)]
        self.assertEqual(
            [("app", "open", None), ("app", "data", "a55a"), ("device", "data", b"ack:\xa5\x5a".hex()),
             ("app", "close", None)],
            [(l["dir"], l["op"], l.get("hex")) for l in lines],
        )
        self.assertEqual({"fef0"}, {l["uuid"] for l in lines})


if __name__ == "__main__":
    unittest.main()
