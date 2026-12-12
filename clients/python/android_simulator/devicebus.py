"""A node on a device bus (sim-device-bus/1, docs/schema/sim-device-bus.schema.json), in plain Python:
no Android, no JVM. It is the conformance peer of docs/design/SIMULATOR_WIRE_CONTRACTS.md: a second,
non-Robolectric implementation of the contract, which joins a device's hub as an app process would,
calls the world's and other nodes' binders, and exports binders of its own that they call back.

    bus = DeviceBusNode.from_manifest("node.json")  # or DeviceBusNode(port, "com.example.peer")
    services = bus.request("android", "worldServices", {})["services"]
    thermal = next(s["binder"] for s in services if s["name"] == "thermalservice")
    reply = bus.transact(thermal, 8, Parcel().interface_token("android.os.IThermalService"))
    reply.read_exception(); status = reply.read_int()

Parcels are binder-wire/1 items, the one encoding every node reads; this node never speaks
parcel-jser, so no node sends it one. A transport frame is a big-endian length, then one JSON
object (sim-transport/1).
"""

import itertools
import json
import os
import queue
import socket
import struct
import threading

PROTOCOL = "binder-wire/1"
FLAG_ONEWAY = 1
DEAD_OBJECT = -32
UNKNOWN_TRANSACTION = -74
EX_ILLEGAL_STATE = -5


class BusError(Exception):
    """A request's `error` (sim-transport/1's `$defs/error`): its `code`, `message` and `class`."""

    def __init__(self, error):
        super().__init__("%s: %s" % (error.get("code"), error.get("message")))
        self.code = error.get("code")
        self.error = error


class Parcel:
    """A parcel as binder-wire/1 items: written in order, read back in order."""

    def __init__(self, items=None):
        self.items = list(items or [])
        self._at = 0

    def _write(self, tag, value):
        self.items.append([tag, value])
        return self

    def write_int(self, value):
        return self._write("i", int(value))

    def write_long(self, value):
        return self._write("l", int(value))

    def write_string(self, value):
        return self._write("s", value)

    def write_binder(self, ref):
        return self._write("o", ref)

    def write_bool(self, value):
        return self.write_int(1 if value else 0)

    def interface_token(self, descriptor):
        """What Parcel.writeInterfaceToken writes: a strict-mode policy, then the descriptor."""
        return self.write_int(0).write_string(descriptor)

    def no_exception(self):
        """What a reply that returned starts with: writeNoException."""
        return self.write_int(0)

    def _read(self, tag):
        item = self.items[self._at]
        if item[0] != tag:
            raise ValueError("item %d is %r, not %r" % (self._at, item, tag))
        self._at += 1
        return item[1]

    def read_int(self):
        return self._read("i")

    def read_long(self):
        return self._read("l")

    def read_string(self):
        return self._read("s")

    def read_binder(self):
        return self._read("o")

    def read_bool(self):
        return self.read_int() != 0

    def read_exception(self):
        """readException: raises when the reply carries one."""
        code = self.read_int()
        if code != 0:
            raise BusError({"code": code, "message": self.read_string()})

    def enforce_interface(self, descriptor):
        self.read_int()
        found = self.read_string()
        if found != descriptor:
            raise ValueError("a call for %s, not %s" % (found, descriptor))


class DeviceBusNode:
    """One node on the device bus at [hub], a loopback port or a Unix socket's path as sim-launch/1
    writes it: [address] is `<package>` or `<package>:<process>`; [from_manifest] takes both from a
    sim-launch/1 document. It says hello, answers every newcomer's first hello with its own, answers
    `ping` and calls into the binders it exported ([export]), and matches replies to [request]s.
    [frames] keeps every frame it sent and read, in order, for a test to check against the schema."""

    @classmethod
    def from_manifest(cls, manifest, timeout=10.0):
        """The node a sim-launch/1 document describes: a path to one, or the parsed document."""
        if not isinstance(manifest, dict):
            with open(manifest, encoding="utf-8") as f:
                manifest = json.load(f)
        if manifest.get("protocol") != "sim-launch/1":
            raise ValueError("not a sim-launch/1 manifest: %r" % manifest.get("protocol"))
        if "bus" not in manifest:
            raise ValueError("the manifest puts %s on no device bus" % manifest["address"])
        return cls(manifest["bus"]["hub"], manifest["address"], timeout=timeout)

    def __init__(self, hub, address, host="127.0.0.1", timeout=10.0):
        self.address = address
        self.package = address.split(":")[0]
        self.life = os.urandom(6).hex()
        self.timeout = timeout
        self.frames = []
        self.speaks = {}
        hub = str(hub).strip()
        if hub.isdigit():
            self._socket = socket.create_connection((host, int(hub)))
            self._socket.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        else:
            self._socket = socket.socket(socket.AF_UNIX, socket.SOCK_STREAM)
            self._socket.connect(hub)
        self._lock = threading.Lock()
        self._ids = itertools.count(1)
        self._waiting = {}
        self._binders = {}
        self._binder_ids = itertools.count(1)
        self._oneways = {}
        self._heard = queue.Queue()
        self._closed = threading.Event()
        self._send(self._hello())
        threading.Thread(target=self._read_loop, name="devicebus-" + address, daemon=True).start()

    # -- what a test does -------------------------------------------------------------------------

    def export(self, on_transact):
        """A binder of this node: [on_transact](code, data: Parcel, flags) returns the reply Parcel
        (None for an empty one). Returns its ref, `{owner, life, id}`, to write into a parcel."""
        binder_id = next(self._binder_ids)
        self._binders[binder_id] = on_transact
        return {"owner": self.address, "life": self.life, "id": binder_id}

    def request(self, to, op, body, timeout=None):
        """Asks [to] for [op]; returns its reply's body, or raises BusError with its error."""
        request_id = next(self._ids)
        answer = queue.Queue(maxsize=1)
        self._waiting[(to, request_id)] = answer
        self._send(self._request(to, request_id, op, body))
        try:
            frame = answer.get(timeout=timeout or self.timeout)
        except queue.Empty:
            raise TimeoutError("%s did not answer %s in time" % (to, op)) from None
        finally:
            self._waiting.pop((to, request_id), None)
        if "error" in frame:
            raise BusError(frame["error"])
        return frame["body"]

    def transact(self, binder, code, data, flags=0):
        """IBinder.transact on another node's [binder]: its reply Parcel. A oneway call returns an
        empty one at once, as a binder does: its reply, when it comes, is dropped unread."""
        body = {"binder": binder["id"], "life": binder["life"], "code": code, "flags": flags,
                "items": data.items}
        if flags & FLAG_ONEWAY:
            self._send(self._request(binder["owner"], next(self._ids), "binderTransact", body))
            return Parcel()
        return Parcel(self.request(binder["owner"], "binderTransact", body).get("items", []))

    def broadcast(self, event, body):
        self._send({"type": "broadcast", "from": self.address, "event": event, "body": body})

    def heard(self, timeout=None):
        """The next broadcast another node sent: a frame."""
        return self._heard.get(timeout=timeout or self.timeout)

    def close(self):
        self._closed.set()
        self._stop_oneways()
        try:
            # A reader blocked in recv only wakes, and the hub only sees this node go, once the
            # connection is shut down: close() alone leaves both waiting.
            self._socket.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        try:
            self._socket.close()
        except OSError:
            pass

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        self.close()

    # -- the wire ---------------------------------------------------------------------------------

    def _hello(self, to=None):
        frame = {"type": "hello", "from": self.address, "pid": os.getpid(), "package": self.package,
                 "speaks": [PROTOCOL]}
        if to is not None:
            frame["to"] = to
        return frame

    def _request(self, to, request_id, op, body):
        return {"type": "request", "from": self.address, "to": to, "pid": os.getpid(),
                "package": self.package, "id": request_id, "op": op, "body": body}

    def _send(self, frame):
        data = json.dumps(frame, separators=(",", ":")).encode("utf-8")
        with self._lock:
            self.frames.append(frame)
            self._socket.sendall(struct.pack(">i", len(data)) + data)

    def _read_exactly(self, n):
        chunks = []
        while n:
            chunk = self._socket.recv(n)
            if not chunk:
                raise EOFError
            chunks.append(chunk)
            n -= len(chunk)
        return b"".join(chunks)

    def _read_loop(self):
        try:
            while not self._closed.is_set():
                (length,) = struct.unpack(">i", self._read_exactly(4))
                frame = json.loads(self._read_exactly(length).decode("utf-8"))
                with self._lock:
                    self.frames.append(frame)
                self._receive(frame)
        except (EOFError, OSError, ValueError):
            pass
        finally:
            self._stop_oneways()
            for answer in list(self._waiting.values()):
                answer.put({"error": {"code": DEAD_OBJECT, "message": "the hub went away"}})

    def _receive(self, frame):
        kind = frame.get("type")
        if kind == "hello":
            sender = frame.get("from")
            if sender == self.address:
                return
            first = sender not in self.speaks
            self.speaks[sender] = frame.get("speaks", [])
            if first and "to" not in frame:
                self._send(self._hello(to=sender))
        elif kind == "bye":
            self.speaks.pop(frame.get("from"), None)
            for (to, _), answer in list(self._waiting.items()):
                if to == frame.get("from"):
                    answer.put({"error": {"code": DEAD_OBJECT, "message": to + " left"}})
        elif kind == "reply":
            answer = self._waiting.get((frame.get("from"), frame.get("id")))
            if answer is not None:
                answer.put(frame)
        elif kind == "broadcast":
            self._heard.put(frame)
        elif kind == "request":
            body = frame.get("body") or {}
            if frame.get("op") == "binderTransact" and body.get("flags", 0) & FLAG_ONEWAY:
                self._oneway(body.get("binder")).put(frame)
            else:
                threading.Thread(target=self._answer, args=(frame,), daemon=True).start()

    def _oneway(self, binder_id):
        """[binder_id]'s oneway calls, run one at a time in the order they came, as a binder runs
        them; calls into different binders, and every other request, still run side by side."""
        with self._lock:
            calls = self._oneways.get(binder_id)
            if calls is None:
                calls = self._oneways[binder_id] = queue.Queue()

                def run():
                    while True:
                        frame = calls.get()
                        if frame is None:  # the node closed, or its connection went
                            return
                        self._answer(frame)

                threading.Thread(target=run, name="oneway-%s" % binder_id, daemon=True).start()
        return calls

    def _stop_oneways(self):
        """Ends each binder's oneway worker once it has run what it holds."""
        with self._lock:
            workers, self._oneways = list(self._oneways.values()), {}
        for calls in workers:
            calls.put(None)

    def _answer(self, frame):
        reply = {"type": "reply", "from": self.address, "to": frame["from"], "id": frame["id"]}
        try:
            reply["body"] = self._serve(frame["op"], frame.get("body", {}))
        except BusError as e:
            reply["error"] = e.error
        except Exception as e:  # what the handler threw: UNKNOWN_ERROR with its class
            reply["error"] = {"code": -2147483648, "message": str(e), "class": type(e).__name__}
        self._send(reply)

    def _serve(self, op, body):
        if op == "ping":
            return {}
        if op == "binderTransact":
            on_transact = self._binders.get(body["binder"])
            if on_transact is None or body.get("life") != self.life:
                raise BusError({"code": DEAD_OBJECT, "message": "no binder %s" % body["binder"]})
            reply = on_transact(body["code"], Parcel(body.get("items", [])), body.get("flags", 0))
            answer = {"handled": True}
            if not body.get("flags", 0) & FLAG_ONEWAY:
                answer["items"] = (reply or Parcel()).items
            return answer
        raise BusError({"code": UNKNOWN_TRANSACTION,
                        "message": "%s does not handle %s" % (self.address, op)})
