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
