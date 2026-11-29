"""Bluetooth LE peripherals a test plays: advertised to the app's scans, with a GATT server whose
writes the test answers with notifications.

    radio = GattPeripheral(
        sim, "C0:FF:EE:12:34:56", "MeshCore-SIM1",
        services={NUS: [Characteristic(RX, "write", "writeNoResponse"), Characteristic(TX, "notify")]},
    )
    radio.on_write(RX, lambda frame: [answer(frame)], reply_on=TX)
    radio.advertise()

The app's real Bluetooth stack code runs: scan filters, `connectGatt`, service discovery, MTU,
the CCCD write that subscribes, and each write and notification.
"""

from __future__ import annotations

import queue
import sys
import threading
import time
from dataclasses import dataclass, field
from typing import Callable, Iterable

from .simulator import Simulator, SimulatorError


@dataclass
class Characteristic:
    uuid: str
    properties: tuple[str, ...] = ()
    value: bytes | None = None

    def __init__(self, uuid: str, *properties: str, value: bytes | None = None) -> None:
        self.uuid = uuid.lower()
        self.properties = properties
        self.value = value

    def spec(self) -> dict:
        out = {"uuid": self.uuid, "properties": list(self.properties)}
        if self.value is not None:
            out["value"] = self.value.hex()
        return out


@dataclass
class Received:
    """A write the app made: the characteristic and its bytes."""

    characteristic: str
    value: bytes
    at: float = field(default_factory=time.time)


WriteHandler = Callable[[bytes], "Iterable[bytes] | bytes | None"]


class GattPeripheral:
    """One peripheral in range of the simulated phone ([device] for a paired or multi-app run)."""

    def __init__(
        self,
        sim: Simulator,
        address: str,
        name: str,
        *,
        services: dict[str, list[Characteristic]],
        rssi: int = -60,
        advertised: Iterable[str] | None = None,
        manufacturer_data: dict | None = None,
        device: str | None = None,
    ) -> None:
        self.sim = sim
        self.address = address.upper()
        self.name = name
        self.services = {uuid.lower(): chars for uuid, chars in services.items()}
        self.rssi = rssi
        self.advertised = [u.lower() for u in (advertised or self.services.keys())]
        self.manufacturer_data = manufacturer_data
        self.device = device
        #: Every write the app made, in order.
        self.received: list[Received] = []
        self._handlers: dict[str, tuple[WriteHandler, str | None]] = {}
        self._serial = threading.Lock()
        sim.on(self._is_mine, self._on_gatt)

    # -- in range ---------------------------------------------------------------------------------

    def advertise(self) -> dict:
        """Puts the peripheral on air: the app's scans whose filters match get it, now and later."""
        args = {
            "op": "advertise",
            "address": self.address,
            "name": self.name,
            "rssi": self.rssi,
            "serviceUuids": self.advertised,
            "connectable": True,
            "gatt": {
                "services": [
                    {"uuid": uuid, "characteristics": [c.spec() for c in chars]}
                    for uuid, chars in self.services.items()
                ]
            },
        }
        if self.manufacturer_data:
            args["manufacturerData"] = self.manufacturer_data
        return self._bt(**args)

    def disconnect(self) -> dict:
        """The peripheral drops its connections (the app's `onConnectionStateChange`)."""
        return self._bt(op="disconnect", address=self.address)

    def out_of_range(self) -> dict:
        """The peripheral leaves: connections time out and scans no longer see it."""
        return self._bt(op="remove", address=self.address)

    # -- answering --------------------------------------------------------------------------------

    def on_write(self, characteristic: str, handler: WriteHandler, *, reply_on: str | None = None) -> None:
        """Calls [handler] with each value the app writes to [characteristic], one at a time, off the
        event thread. What it returns (bytes, or an iterable of them) is notified on [reply_on]."""
        self._handlers[characteristic.lower()] = (handler, reply_on.lower() if reply_on else None)

    def notify(self, characteristic: str, value: bytes, *, retry_for: float = 2.0) -> dict:
        """Notifies [value] on [characteristic] to the subscribed clients. A notification before the
        app has subscribed reaches nobody, as on a device; it is retried for [retry_for] seconds so
        a reply does not race the app's CCCD write."""
        deadline = time.time() + retry_for
        while True:
            result = self._bt(
                op="notify", address=self.address, characteristic=characteristic, value=value.hex()
            )
            if result.get("delivered") or time.time() > deadline:
                return result
            time.sleep(0.1)

    def writes(self, characteristic: str | None = None) -> list[bytes]:
        """The values the app wrote (to [characteristic], or to any)."""
        return [r.value for r in self.received if characteristic in (None, r.characteristic)]

    # -- plumbing ---------------------------------------------------------------------------------

    def _bt(self, **args) -> dict:
        if self.device:
            args["device"] = self.device
        return self.sim.cmd("bluetooth", **args)

    def _is_mine(self, event: dict) -> bool:
        if event.get("event") != "gatt" or (event.get("address") or "").upper() != self.address:
            return False
        return self.device is None or event.get("device") in (None, self.device)

    def _on_gatt(self, event: dict) -> None:
        if event.get("op") != "write" or not event.get("value"):
            return
        uuid = (event.get("uuid") or "").lower()
        value = bytes.fromhex(event["value"])
        self.received.append(Received(uuid, value))
        handler = self._handlers.get(uuid)
        if handler is not None:
            # Off the event thread: the answer is commands, and replies to them arrive on the
            # reader. Serialized, as a peripheral handles one request at a time.
            threading.Thread(target=self._answer, args=(handler, value), daemon=True).start()

    def _answer(self, handler: tuple[WriteHandler, str | None], value: bytes) -> None:
        fn, reply_on = handler
        with self._serial:
            try:
                replies = fn(value)
            except Exception as e:
                print(f"android_simulator: {self.name} write handler failed: {e!r}")
                return
            if replies is None or reply_on is None:
                return
            if isinstance(replies, (bytes, bytearray)):
                replies = [bytes(replies)]
            for reply in replies:
                try:
                    self.notify(reply_on, reply)
                except SimulatorError as e:
                    print(f"android_simulator: {self.name} notify failed: {e}")
                    return


DataHandler = Callable[[bytes], "Iterable[bytes] | bytes | None"]


@dataclass
class RfcommData:
    """Bytes the app wrote to one of its RFCOMM sockets."""

    socket: int
    value: bytes
    at: float = field(default_factory=time.time)


class RfcommPeer:
    """A classic Bluetooth device the app opens RFCOMM sockets to (a headset's control channel, a
    serial-port device), played by the test. It connects as headphones do (`bluetooth connect`),
    offering the services in [uuids]; each socket the app connects to one is the test's: what the
    app writes goes to the [on_data] handler, and what that returns is written back on the same
    socket.

        headset = RfcommPeer(sim, "A4:C1:38:00:5A:02", "Pool Phones", uuids=[OPENSWIM], battery=70)
        headset.on_data(lambda frame: answer(frame))
        headset.connect()
        socket = headset.wait_open()

    [profiles] are its audio profiles (None: the simulator's default, A2DP and HFP; `[]` for a
    device without audio); [spec] goes to `bluetooth connect` as is (`rfcomm`, `deviceClass`, …).
    """

    def __init__(
        self,
        sim: Simulator,
        address: str,
        name: str,
        *,
        uuids: Iterable[str] = (),
        profiles: Iterable[str] | None = None,
        battery: int | None = None,
        device: str | None = None,
        **spec,
    ) -> None:
        self.sim = sim
        self.address = address.upper()
        self.name = name
        self.uuids = [u.lower() for u in uuids]
        self.profiles = None if profiles is None else list(profiles)
        self.battery = battery
        self.device = device
        self.spec = spec
        #: Every write the app made, in order, on any socket.
        self.received: list[RfcommData] = []
        #: The sockets open now: their id to their service UUID.
        self.sockets: dict[int, str] = {}
        self._handler: DataHandler | None = None
        # One at a time and in order, off the event thread: an answer is commands, whose replies
        # arrive on the reader. It ends with the session: `None` is its stop.
        self._work: queue.Queue = queue.Queue()
        self._worker = threading.Thread(target=self._serve, name=f"rfcomm-{name}", daemon=True)
        self._worker.start()
        sim.on(self._is_mine, self._on_rfcomm)
        sim.on_close(lambda: self._work.put(None))

    # -- connection -------------------------------------------------------------------------------

    def connect(self) -> dict:
        """Connects it, bonded, as headphones connect; from then the app's sockets to [uuids]
        open."""
        args = {"op": "connect", "address": self.address, "name": self.name, **self.spec}
        if self.uuids:
            args["uuids"] = self.uuids
        if self.profiles is not None:
            args["profiles"] = self.profiles
        if self.battery is not None:
            args["battery"] = self.battery
        return self._bt(**args)

    def disconnect(self) -> dict:
        """It disconnects: its sockets close, and the app's reads return -1."""
        return self._bt(op="disconnect", address=self.address)

    def out_of_range(self) -> dict:
        """It leaves: disconnected, and gone from discovery."""
        return self._bt(op="remove", address=self.address)

    def wait_open(self, *, since: int = 0, timeout: float = 20) -> int:
        """The id of the first socket the app opened to it at or after [since]."""
        return self._wait("open", since, timeout)["socket"]

    def wait_closed(
        self, socket: int | None = None, *, since: int = 0, timeout: float = 20
    ) -> dict:
        """The `close` event of [socket] (of any of its sockets, for None) at or after [since]."""
        return self._wait("close", since, timeout, socket)

    # -- the bytes --------------------------------------------------------------------------------

    def on_data(self, handler: DataHandler) -> None:
        """Calls [handler] with each value the app writes, one at a time and in order, off the event
        thread. What it returns (bytes, or an iterable of them) is written back on the socket the
        value came from. A frame the app split over writes arrives as those writes."""
        self._handler = handler

    def send(self, value: bytes, socket: int | None = None) -> dict:
        """Writes [value] for the app to read on [socket] (default: the newest open one)."""
        args = {"op": "rfcomm", "address": self.address, "value": bytes(value).hex()}
        if socket is not None:
            args["socket"] = socket
        return self._bt(**args)

    def close(self, socket: int | None = None) -> dict:
        """Closes [socket] (default: the newest open one) from the device's side."""
        args = {"op": "rfcommClose", "address": self.address}
        if socket is not None:
            args["socket"] = socket
        return self._bt(**args)

    def writes(self, socket: int | None = None) -> list[bytes]:
        """The values the app wrote (on [socket], or on any)."""
        return [r.value for r in self.received if socket in (None, r.socket)]

    # -- plumbing ---------------------------------------------------------------------------------

    def _bt(self, **args) -> dict:
        if self.device:
            args["device"] = self.device
        return self.sim.cmd("bluetooth", **args)

    def _is_mine(self, event: dict) -> bool:
        if event.get("event") != "rfcomm" or (event.get("address") or "").upper() != self.address:
            return False
        return self.device is None or event.get("device") in (None, self.device)

    def _wait(self, op: str, since: int, timeout: float, socket: int | None = None) -> dict:
        return self.sim.wait_event(
            lambda e: self._is_mine(e)
            and e.get("op") == op
            and (socket is None or e.get("socket") == socket),
            since=since,
            timeout=timeout,
        )

    def _on_rfcomm(self, event: dict) -> None:
        op, socket = event.get("op"), event.get("socket")
        if op == "open":
            self.sockets[socket] = event.get("uuid")
        elif op == "close":
            self.sockets.pop(socket, None)
        elif op == "write" and event.get("value"):
            value = bytes.fromhex(event["value"])
            self.received.append(RfcommData(socket, value))
            if self._handler is not None:
                self._work.put((socket, value))

    def _serve(self) -> None:
        while True:
            work = self._work.get()
            if work is None:
                return
            socket, value = work
            try:
                replies = self._handler(value)
            except Exception as e:
                print(f"android_simulator: {self.name} data handler failed: {e!r}", file=sys.stderr)
                continue
            if replies is None:
                continue
            if isinstance(replies, (bytes, bytearray)):
                replies = [bytes(replies)]
            for reply in replies:
                try:
                    self.send(reply, socket)
                except SimulatorError as e:
                    print(f"android_simulator: {self.name} write failed: {e}", file=sys.stderr)
                    break
