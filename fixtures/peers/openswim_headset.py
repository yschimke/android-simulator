#!/usr/bin/env python3
"""A swimming headset's RFCOMM control channel, as a simulator peer: Shokz OpenSwim Pro's `A5 5A`
envelope (a four-byte type, a little-endian tagged payload, a CRC-16/Modbus with a per-class seed)
on the vendor `0xFEF0` service.

    peer:
      - { name: headset, command: [python3, peers/openswim_headset.py, "A4:C1:38:00:5A:02"],
          addresses: ["A4:C1:38:00:5A:02"] }

Each request frame the app writes is answered with an acknowledgement of its command (the
command's id with bit 15 set), the reply the headset gives to a state query, a media key, a
volume, working-mode, playback-order or EQ setter. The headset keeps no state: it acknowledges
what it is told. Every request is logged to stderr as `[peer headset] request …`.
"""

import struct
import sys
import threading

import _client  # puts android_simulator on the path
from android_simulator import Simulator

ADDRESS = (sys.argv[1] if len(sys.argv) > 1 else "A4:C1:38:00:5A:02").upper()
HEADER = 12
RESPONSE = 0x101
RESPONSE_SEED = 0x7649


def crc16(data: bytes, seed: int) -> int:
    crc = seed
    for b in data:
        crc ^= b
        for _ in range(8):
            crc = (crc >> 1) ^ 0xA001 if crc & 1 else crc >> 1
    return crc & 0xFFFF


def frame(payload: bytes, type_: int = RESPONSE, seed: int = RESPONSE_SEED) -> bytes:
    return (
        b"\xa5\x5a"
        + struct.pack("<HIHH", len(payload) + 4, type_, len(payload), crc16(payload, seed))
        + payload
    )


def answer(request: bytes) -> bytes:
    """The acknowledgement of one request frame: its command id (the eighth word) | 0x8000."""
    payload = request[HEADER:]
    words = struct.unpack("<%dI" % (len(payload) // 4), payload[: len(payload) // 4 * 4])
    command = words[7] if len(words) > 7 else 0
    return frame(struct.pack("<10I", 1, 32, 2, 4, 1, 3, 4, 0x8000 | command, 4, 0))


class Headset:
    def __init__(self, sim: Simulator) -> None:
        self.sim = sim
        self.buffers: dict[int, bytes] = {}
        self.lock = threading.Lock()
        _client.on_every(sim, self.is_mine, self.on_rfcomm)

    @staticmethod
    def is_mine(event: dict) -> bool:
        return event.get("event") == "rfcomm" and (event.get("address") or ADDRESS).upper() == ADDRESS

    def on_rfcomm(self, event: dict) -> None:
        socket = event.get("socket")
        if event.get("op") in ("open", "close"):
            print(f"socket {socket} {event['op']}")
            self.buffers.pop(socket, None)
            return
        if event.get("op") != "write" or not event.get("value"):
            return
        with self.lock:
            data = self.buffers.get(socket, b"") + bytes.fromhex(event["value"])
            frames, data = split(data)
            self.buffers[socket] = data
        for request in frames:
            print(f"request {request.hex()}")
            # Off the event thread: the reply to this command arrives on the reader.
            threading.Thread(target=self.reply, args=(socket, answer(request)), daemon=True).start()

    def reply(self, socket: int, value: bytes) -> None:
        try:
            self.sim.cmd("bluetooth", op="rfcomm", address=ADDRESS, socket=socket, value=value.hex())
        except Exception as e:  # the socket closed meanwhile
            print(f"reply on socket {socket} failed: {e}")


def split(data: bytes) -> tuple[list[bytes], bytes]:
    """Whole `A5 5A` frames from the front of [data], and what is left of a partial one."""
    frames = []
    while True:
        start = data.find(b"\xa5\x5a")
        if start < 0:
            # A marker split across writes: its A5 starts the next frame.
            return frames, b"\xa5" if data.endswith(b"\xa5") else b""
        data = data[start:]
        if len(data) < HEADER:
            return frames, data
        (length,) = struct.unpack_from("<H", data, 8)
        if len(data) < HEADER + length:
            return frames, data
        frames.append(data[: HEADER + length])
        data = data[HEADER + length :]


if __name__ == "__main__":
    sim = Simulator.peer()
    Headset(sim)
    print(f"OpenSwim headset {ADDRESS} listening")
    sim.serve()
