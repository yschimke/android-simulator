#!/usr/bin/env python3
"""A Nordic UART Service (NUS) serial device, as a simulator peer: a BLE peripheral advertising the
NUS service, whose RX characteristic the app writes and whose TX characteristic notifies it.

    peer:
      - { name: uart, command: [python3, peers/nus_serial.py, "C0:FF:EE:00:4E:01", UART-SIM],
          addresses: ["C0:FF:EE:00:4E:01"] }

It is a loopback, the usual bench test for a serial link: each write comes back on TX unchanged
(in MTU-sized notifications, as a UART bridge forwards them). $NUS_MODE=silent only logs the
writes, for a test that answers them itself (`bluetooth notify`); $NUS_GREETING is sent once the
app subscribes. Each write is logged on stderr as `[peer uart] rx <hex> <text>`.
"""

import os
import sys
import threading
import time

import _client  # noqa: F401  (puts android_simulator on the path)
from android_simulator import Characteristic, GattPeripheral, Simulator

NUS = "6e400001-b5a3-f393-e0a9-e50e24dcca9e"
RX = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"  # the app writes
TX = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"  # the device notifies
CHUNK = 20  # the default ATT MTU's payload

ADDRESS = sys.argv[1] if len(sys.argv) > 1 else "C0:FF:EE:00:4E:01"
NAME = sys.argv[2] if len(sys.argv) > 2 else "UART-SIM"
MODE = os.environ.get("NUS_MODE", "echo")
GREETING = os.environ.get("NUS_GREETING")


def printable(data: bytes) -> str:
    return "".join(chr(b) if 32 <= b < 127 else "." for b in data)


def received(data: bytes):
    print(f"rx {data.hex()} {printable(data)}")
    if MODE == "silent":
        return None
    return [data[i : i + CHUNK] for i in range(0, len(data), CHUNK)] or None


def greet(uart: GattPeripheral) -> None:
    # Retried until the app has subscribed to TX (its CCCD write), for up to a minute.
    deadline = time.time() + 60
    while time.time() < deadline:
        if uart.notify(TX, GREETING.encode(), retry_for=0).get("delivered"):
            print(f"tx greeting {GREETING!r}")
            return
        time.sleep(0.5)


if __name__ == "__main__":
    sim = Simulator.peer()
    uart = GattPeripheral(
        sim,
        ADDRESS,
        NAME,
        services={NUS: [Characteristic(RX, "write", "writeNoResponse"), Characteristic(TX, "notify")]},
    )
    uart.on_write(RX, received, reply_on=TX)
    uart.advertise()
    print(f"{NAME} {ADDRESS} advertising NUS ({MODE})")
    if GREETING:
        threading.Thread(target=greet, args=(uart,), daemon=True).start()
    sim.serve()
