"""`DeviceBusNode`: two plain-Python nodes over a minimal hub (sim-transport/1's routing: a frame with
`to` to that node, one without to every other). The real hub and world are DeviceBusConformanceTest's,
on the JVM side; this checks the node's own half: hellos answered once, a binder exported and called
back, errors carried, a node that leaves failing what waits on it."""

import json
import os
import socket
import struct
import sys
import threading
import time
import unittest

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.dirname(HERE))
from android_simulator.devicebus import (  # noqa: E402
    DEAD_OBJECT, FLAG_ONEWAY, UNKNOWN_TRANSACTION, BusError, DeviceBusNode, Parcel)


class Hub:
    """Routes frames by `to`, says `bye` for a node whose connection ends."""

    def __init__(self):
        self.server = socket.create_server(("127.0.0.1", 0))
        self.port = self.server.getsockname()[1]
        self.nodes = {}
        self.lock = threading.Lock()
        threading.Thread(target=self.accept, daemon=True).start()

    def accept(self):
        while True:
            try:
                conn, _ = self.server.accept()
            except OSError:
                return
            threading.Thread(target=self.relay, args=(conn,), daemon=True).start()

    @staticmethod
    def read(conn, n):
        data = b""
        while len(data) < n:
            chunk = conn.recv(n - len(data))
            if not chunk:
                raise EOFError
            data += chunk
        return data

    def send(self, conn, frame):
        data = json.dumps(frame).encode()
        try:
            conn.sendall(struct.pack(">i", len(data)) + data)
        except OSError:
            pass

    def relay(self, conn):
        node = None
        try:
            while True:
                (n,) = struct.unpack(">i", self.read(conn, 4))
                frame = json.loads(self.read(conn, n))
                with self.lock:
                    if frame["type"] == "hello" and node is None:
                        node = frame["from"]
                        self.nodes[node] = conn
                    targets = ([self.nodes[frame["to"]]] if frame.get("to") in self.nodes
                               else [c for c in self.nodes.values() if c is not conn])
                for target in targets:
                    self.send(target, frame)
        except (EOFError, OSError):
            pass
        finally:
            with self.lock:
                self.nodes.pop(node, None)
                others = list(self.nodes.values())
            for other in others:
                self.send(other, {"type": "bye", "from": node})

    def joined(self, address, timeout=5):
        """Waits until [address]'s hello has been read, so frames to it are routed."""
        deadline = time.monotonic() + timeout
        while True:
            with self.lock:
                if address in self.nodes:
                    return
            if time.monotonic() > deadline:
                raise TimeoutError("%s never said hello" % address)
            time.sleep(0.005)

    def close(self):
        self.server.close()


class DeviceBusNodeTest(unittest.TestCase):
    def setUp(self):
        self.hub = Hub()
        self.addCleanup(self.hub.close)

    def node(self, address):
        """A node the hub routes to: its hello is read on the hub's own thread for the connection,
        and a frame for a node it has not read yet goes nowhere."""
        node = DeviceBusNode(self.hub.port, address, timeout=5)
        self.addCleanup(node.close)
        self.hub.joined(address)
        return node

    def test_a_binder_is_called_across_and_calls_back(self):
        files = self.node("com.example.files")
        mail = self.node("com.example.mail")
        # mail joined after files: files answered mail's hello, so each knows what the other speaks.
        mail.request("com.example.files", "ping", {})
        self.assertEqual(mail.speaks["com.example.files"], ["binder-wire/1"])
        self.assertEqual(files.speaks["com.example.mail"], ["binder-wire/1"])

        heard = []

        def on_listener(code, data, flags):
            heard.append((code, data.read_string(), flags))

        def on_files(code, data, flags):
            data.enforce_interface("com.example.IFiles")
            name = data.read_string()
            listener = data.read_binder()
            files.transact(listener, 1, Parcel().write_string("saved " + name), flags=1)
            return Parcel().no_exception().write_int(len(name))

        service = files.export(on_files)
        listener = mail.export(on_listener)
        reply = mail.transact(service, 3, Parcel().interface_token("com.example.IFiles")
                              .write_string("notes").write_binder(listener))
        reply.read_exception()
        self.assertEqual(reply.read_int(), 5)
        self.assertEqual(heard, [(1, "saved notes", 1)])

    def test_a_launch_manifest_says_where_to_join(self):
        files = self.node("com.example.files")
        manifest = {"protocol": "sim-launch/1", "address": "com.example.mail:sync",
                    "package": "com.example.mail", "device": "phone",
                    "bus": {"hub": str(self.hub.port), "peers": [], "background": False,
                            "oneProcess": False, "world": False}}
        sync = DeviceBusNode.from_manifest(manifest, timeout=5)
        self.addCleanup(sync.close)
        sync.request("com.example.files", "ping", {})
        self.assertEqual(files.speaks["com.example.mail:sync"], ["binder-wire/1"])
        with self.assertRaises(ValueError):
            DeviceBusNode.from_manifest({**manifest, "protocol": "sim-launch/2"})
        with self.assertRaises(ValueError):
            DeviceBusNode.from_manifest({k: v for k, v in manifest.items() if k != "bus"})

    def test_errors_cross_as_the_bus_says(self):
        files = self.node("com.example.files")
        mail = self.node("com.example.mail")
        with self.assertRaises(BusError) as unknown:
            mail.request("com.example.files", "nothing.here", {})
        self.assertEqual(unknown.exception.code, UNKNOWN_TRANSACTION)
        stale = dict(files.export(lambda *a: None), life="0ld")
        with self.assertRaises(BusError) as dead:
            mail.transact(stale, 1, Parcel())
        self.assertEqual(dead.exception.code, DEAD_OBJECT)
        thrown = files.export(lambda *a: 1 / 0)
        with self.assertRaises(BusError) as failed:
            mail.transact(thrown, 1, Parcel())
        self.assertEqual(failed.exception.code, -2147483648)
        self.assertEqual(failed.exception.error["class"], "ZeroDivisionError")

    def test_a_call_into_a_node_that_leaves_fails_with_dead_object(self):
        files = self.node("com.example.files")
        mail = self.node("com.example.mail")
        mail.request("com.example.files", "ping", {})
        gate = threading.Event()
        binder = files.export(lambda *a: gate.wait(5))
        result = {}

        def call():
            try:
                mail.transact(binder, 1, Parcel())
            except BusError as e:
                result["code"] = e.code

        caller = threading.Thread(target=call)
        caller.start()
        files.close()
        caller.join(5)
        gate.set()
        self.assertEqual(result.get("code"), DEAD_OBJECT)

    def test_oneway_calls_return_at_once_and_run_in_order(self):
        files = self.node("com.example.files")
        mail = self.node("com.example.mail")
        mail.request("com.example.files", "ping", {})
        gate = threading.Event()
        seen = []
        done = threading.Event()

        def on_transact(code, data, flags):
            if code == 1:
                gate.wait(5)  # the first call holds the binder until the test lets it go
            seen.append(data.read_int())
            if len(seen) == 20:
                done.set()

        binder = files.export(on_transact)
        for i in range(20):
            # Each returns without waiting, though the first is still running.
            self.assertEqual(mail.transact(binder, 1 if i == 0 else 2, Parcel().write_int(i),
                                           FLAG_ONEWAY).items, [])
        gate.set()
        self.assertTrue(done.wait(5))
        self.assertEqual(seen, list(range(20)))

    def test_a_closed_node_stops_its_oneway_workers(self):
        files = self.node("com.example.files")
        mail = self.node("com.example.mail")
        mail.request("com.example.files", "ping", {})
        ran = threading.Event()
        binder = files.export(lambda code, data, flags: ran.set())
        mail.transact(binder, 1, Parcel(), FLAG_ONEWAY)
        self.assertTrue(ran.wait(5))
        workers = [t for t in threading.enumerate() if t.name.startswith("oneway-")]
        self.assertTrue(workers)
        files.close()
        for t in workers:
            t.join(5)
            self.assertFalse(t.is_alive(), t.name + " outlived its node")

    def test_a_closed_node_is_gone_from_the_hub(self):
        files = self.node("com.example.files")
        mail = self.node("com.example.mail")
        mail.request("com.example.files", "ping", {})
        self.assertIn("com.example.mail", files.speaks)
        mail.close()  # idle: its reader is blocked in recv
        for _ in range(50):
            if "com.example.mail" not in files.speaks:
                break
            threading.Event().wait(0.1)
        self.assertNotIn("com.example.mail", files.speaks)

    def test_parcels_read_back_in_order_and_refuse_a_wrong_item(self):
        parcel = Parcel().write_int(7).write_long(1 << 40).write_string(None).write_bool(True)
        self.assertEqual(parcel.items, [["i", 7], ["l", 1 << 40], ["s", None], ["i", 1]])
        back = Parcel(parcel.items)
        self.assertEqual((back.read_int(), back.read_long(), back.read_string(), back.read_bool()),
                         (7, 1 << 40, None, True))
        with self.assertRaises(ValueError):
            Parcel([["s", "x"]]).read_int()
        with self.assertRaises(BusError):
            Parcel([["i", -3], ["s", "bad argument"]]).read_exception()


if __name__ == "__main__":
    unittest.main()
