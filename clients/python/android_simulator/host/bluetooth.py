"""A classic Bluetooth device on the host, passed through to the simulator: the simulated phone
sees it connected, and each RFCOMM channel the app opens to it is relayed to the real device.

The device must be paired with the host (bluetoothctl). Its audio is the host's business: if the
host plays through it, the simulated phone's sound reaches it as any other host sound does.
`--record` writes every frame each way, one JSON line each, so what the real device answers can be
compared with what the simulator's scripted device answers.

As a peer, from a fixture:

    peer:
      - name: headset
        command: [python3, -m, android_simulator.host.bluetooth, A4:C1:38:00:5A:02,
                  --uuid, fef0, --channel, "3", --record, build/headset.jsonl]
        addresses: ["A4:C1:38:00:5A:02"]

`--channel` is the RFCOMM channel the device offers the service on (`sdptool browse <address>`).
`--transport tcp:HOST:PORT` relays to a TCP socket instead: a stand-in for the device, in tests.

Only a device you have allowed on this host is relayed, whatever the fixture asks for:
`python3 -m android_simulator.host.allow bluetooth A4:C1:38:00:5A:02`.

Linux only for the real device: BlueZ's RFCOMM sockets (Python's socket.AF_BLUETOOTH).
"""
from __future__ import annotations

import argparse
import json
import os
import queue
import socket
import sys
import threading
import time
from collections import deque
from typing import Callable

from .allow import Allowlist, how_to_allow

BASE_UUID_TAIL = "-0000-1000-8000-00805f9b34fb"


def full_uuid(uuid: str) -> str:
    u = uuid.lower()
    if len(u) == 4:
        return f"0000{u}{BASE_UUID_TAIL}"
    if len(u) == 8:
        return f"{u}{BASE_UUID_TAIL}"
    return u


def rfcomm_transport(address: str, channel: int, allow: Allowlist | None = None) -> Callable[[], socket.socket]:
    """Connects to [address]'s RFCOMM [channel] through BlueZ: only a device [allow] (the user's
    list, by default) has."""
    if not (allow if allow is not None else Allowlist()).allows_bluetooth(address):
        raise SystemExit(f"{address}: " + how_to_allow("bluetooth", address.upper()))
    if not hasattr(socket, "AF_BLUETOOTH"):
        raise SystemExit("this Python has no Bluetooth sockets (Linux with BlueZ is needed)")

    def connect() -> socket.socket:
        s = socket.socket(socket.AF_BLUETOOTH, socket.SOCK_STREAM, socket.BTPROTO_RFCOMM)
        s.connect((address, channel))
        return s

    return connect


def tcp_transport(spec: str) -> Callable[[], socket.socket]:
    """`tcp:HOST:PORT`: a stand-in for the device."""
    _, host, port = spec.split(":", 2)
    return lambda: socket.create_connection((host, int(port)), timeout=10)


class Recorder:
    """Every frame, one JSON line each, to [path]: `{"t", "dir": "app"|"device", "socket", "uuid",
    "hex"}`. With [keep], also the last [keep] in `frames`, for a test; none by default, so a long
    session's traffic is not held in memory."""

    def __init__(self, path: str | None, keep: int = 0) -> None:
        if path and os.path.dirname(path):
            os.makedirs(os.path.dirname(path), exist_ok=True)
        self._file = open(path, "a", buffering=1) if path else None
        self._lock = threading.Lock()
        self.frames: deque[dict] = deque(maxlen=keep)

    def __call__(self, direction: str, sim_socket: int, uuid: str | None, data: bytes | None, op: str = "data") -> None:
        entry = {"t": round(time.time(), 3), "dir": direction, "socket": sim_socket, "op": op}
        if not self._file and not self.frames.maxlen:
            return
        if uuid:
            entry["uuid"] = uuid
        if data is not None:
            entry["hex"] = data.hex()
        with self._lock:
            if self.frames.maxlen:
                self.frames.append(entry)
            if self._file:
                self._file.write(json.dumps(entry) + "\n")


class _Link:
    """One of the app's RFCOMM sockets and its host connection. The app's writes go to [out], in
    order, and one writer thread per link sends them, so a device that stops reading blocks only
    that link's writer, never the simulator's event thread (the app's close still gets through)."""

    def __init__(self, sim_socket: int, uuid: str | None) -> None:
        self.sim_socket = sim_socket
        self.uuid = uuid
        self.host: socket.socket | None = None
        self.out: queue.SimpleQueue[bytes | None] = queue.SimpleQueue()
        self.closed = False
        self.app_closed = False  # the app closed its end: what it wrote before still goes out
        self.lock = threading.Lock()


_CLOSE = b""  # queued by the app's close, after its writes (an empty write never is: see _on_rfcomm)


class RfcommPassthrough:
    """Relays the app's RFCOMM sockets to [address] (a peer's `rfcomm` events) through [connect]."""

    def __init__(
        self,
        sim,
        address: str,
        connect: Callable[[], socket.socket],
        uuids: list[str] | None = None,
        record: Recorder | None = None,
    ) -> None:
        self.sim = sim
        self.address = address.upper()
        self.connect = connect
        self.uuids = {full_uuid(u) for u in uuids} if uuids else None
        self.record = record or Recorder(None)
        self.links: dict[int, _Link] = {}
        #: How long an app's close waits for its earlier writes to reach the device before the
        #: connection is cut anyway (a device that stopped reading).
        self.drain_timeout = 5.0

    def attach(self) -> "RfcommPassthrough":
        self.sim.on("rfcomm", self._on_rfcomm)
        return self

    def _on_rfcomm(self, event: dict) -> None:
        # The simulator's event thread: nothing here waits on the device.
        if str(event.get("address", "")).upper() != self.address:
            return
        op, sim_socket = event.get("op"), event.get("socket")
        if op == "open":
            uuid = event.get("uuid")
            if self.uuids is not None and uuid and full_uuid(uuid) not in self.uuids:
                return
            link = _Link(sim_socket, uuid)
            self.links[sim_socket] = link
            self.record("app", sim_socket, uuid, None, "open")
            threading.Thread(target=self._write, args=(link,), name=f"rfcomm-{sim_socket}", daemon=True).start()
        elif op == "write":
            link = self.links.get(sim_socket)
            if link is None:
                return
            data = bytes.fromhex(event.get("value", ""))
            if not data:
                return
            self.record("app", sim_socket, link.uuid, data)
            link.out.put(data)
        elif op == "close":
            link = self.links.pop(sim_socket, None)
            if link is not None:
                self.record("app", sim_socket, link.uuid, None, "close")
                # After the writes before it, on the link's writer; cut short if they don't drain.
                link.app_closed = True
                link.out.put(_CLOSE)
                timer = threading.Timer(self.drain_timeout, self._close, args=(link, True))
                timer.daemon = True
                timer.start()

    def _write(self, link: _Link) -> None:
        """Connects, starts the reader, then sends the app's writes in order until the link closes."""
        try:
            host = self.connect()
        except OSError as e:
            print(f"bluetooth passthrough: {self.address} refused the connection: {e}", file=sys.stderr)
            self._close(link, from_app=False)
            return
        with link.lock:
            if link.closed:
                host.close()
                return
            link.host = host
        threading.Thread(target=self._read, args=(link, host), daemon=True).start()
        while True:
            data = link.out.get()
            if data is None or link.closed:
                return
            if data is _CLOSE:
                self._close(link, from_app=True)
                return
            try:
                host.sendall(data)
            except OSError as e:
                if not link.closed:
                    print(f"bluetooth passthrough: write to {self.address} failed: {e}", file=sys.stderr)
                    self._close(link, from_app=False)
                return

    def _read(self, link: _Link, host: socket.socket) -> None:
        host.settimeout(None)
        while True:
            try:
                data = host.recv(4096)
            except OSError:
                data = b""
            if not data:
                break
            self.record("device", link.sim_socket, link.uuid, data)
            if link.app_closed:
                continue  # nothing to give it to: the app's socket is gone
            try:
                self.sim.cmd("bluetooth", op="rfcomm", address=self.address, socket=link.sim_socket, value=data.hex())
            except Exception as e:  # noqa: BLE001: the app closed its end meanwhile
                print(f"bluetooth passthrough: {e}", file=sys.stderr)
                break
        self._close(link, from_app=False)

    def _close(self, link: _Link, from_app: bool) -> None:
        with link.lock:
            if link.closed:
                return
            link.closed = True
            host, link.host = link.host, None
        link.out.put(None)  # wakes the writer
        if host is not None:
            try:
                # shutdown, not only close: it wakes the reader blocked in recv, and the device sees the hang-up.
                host.shutdown(socket.SHUT_RDWR)
            except OSError:
                pass
            try:
                host.close()
            except OSError:
                pass
        if not from_app and not link.app_closed:
            # The device ended it: so does the app's socket.
            self.links.pop(link.sim_socket, None)
            self.record("device", link.sim_socket, link.uuid, None, "close")
            try:
                self.sim.cmd("bluetooth", op="rfcommClose", address=self.address, socket=link.sim_socket)
            except Exception:  # noqa: BLE001: already closed on the app's side
                pass


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("address", help="the device's Bluetooth address")
    parser.add_argument("--name", help="its name on the simulated phone (default: the address)")
    parser.add_argument("--uuid", action="append", default=[], help="an RFCOMM service it offers (fef0); repeat")
    parser.add_argument("--channel", type=int, help="the RFCOMM channel of that service on the real device")
    parser.add_argument("--transport", help="tcp:HOST:PORT: relay to a stand-in for the device instead")
    parser.add_argument("--battery", type=int, help="its battery level on the simulated phone")
    parser.add_argument("--no-connect", action="store_true", help="the fixture connects it; only relay")
    parser.add_argument("--record", help="append every frame to this file, one JSON line each")
    args = parser.parse_args(argv)
    if args.transport:
        connect = tcp_transport(args.transport)  # a stand-in, not the host's device: no opt-in needed
    elif args.channel is not None:
        connect = rfcomm_transport(args.address, args.channel)
    else:
        parser.error("--channel (or --transport) is needed")

    from android_simulator import Simulator

    sim = Simulator.peer()
    # Listening before connecting: an app that opens its socket on the connection's broadcast does
    # so while `connect` runs, and an event with no handler yet is not replayed.
    RfcommPassthrough(sim, args.address, connect, args.uuid or None, Recorder(args.record)).attach()
    if not args.no_connect:
        extra = {"battery": args.battery} if args.battery is not None else {}
        sim.cmd("bluetooth", op="connect", address=args.address.upper(), name=args.name or args.address.upper(),
                uuids=[full_uuid(u) for u in args.uuid], **extra)
    print(f"relaying {args.address}'s RFCOMM to {args.transport or f'channel {args.channel}'}", file=sys.stderr)
    sim.serve()


if __name__ == "__main__":
    main()
