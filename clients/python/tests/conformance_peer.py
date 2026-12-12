"""The device bus's conformance peer, run by the JVM's DeviceBusConformanceTest against a real hub and
the real world: a plain-Python node that calls the world's ThermalService, exports a listener the
world calls back, and is told an op the world does not handle. Each step prints one JSON line;
the JVM side reads them, and acts on the device between them.

    python3 -I conformance_peer.py <hub port> <clients/python dir> [<repo root>]

With a repo root and jsonschema installed, it also checks every frame it sent and read against
docs/schema with scripts/wire_check.py.
"""

import json
import queue
import sys

sys.path.insert(0, sys.argv[2])
from android_simulator.devicebus import BusError, DeviceBusNode, Parcel  # noqa: E402

THERMAL = "android.os.IThermalService"
LISTENER = "android.os.IThermalStatusListener"
REGISTER_THERMAL_STATUS_LISTENER = 6
GET_CURRENT_THERMAL_STATUS = 8
ON_STATUS_CHANGE = 1


def say(**line):
    print(json.dumps(line), flush=True)


def main():
    port = int(sys.argv[1])
    with DeviceBusNode(port, "com.example.conformance") as bus:
        services = bus.request("android", "worldServices", {})
        thermal = next(s["binder"] for s in services["services"] if s["name"] == "thermalservice")
        say(step="services", protocol=services["protocol"], speaks=bus.speaks.get("android"))

        reply = bus.transact(thermal, GET_CURRENT_THERMAL_STATUS, Parcel().interface_token(THERMAL))
        reply.read_exception()
        say(step="status", status=reply.read_int())

        heard = queue.Queue()

        def on_status(code, data, flags):
            data.enforce_interface(LISTENER)
            heard.put((code, data.read_int(), flags))

        listener = bus.export(on_status)
        reply = bus.transact(thermal, REGISTER_THERMAL_STATUS_LISTENER,
                             Parcel().interface_token(THERMAL).write_binder(listener))
        reply.read_exception()
        registered = reply.read_bool()
        code, status, flags = heard.get(timeout=10)
        say(step="registered", registered=registered, code=code, status=status, oneway=flags & 1)

        # The JVM side changes the status now; the world calls the listener again.
        code, status, flags = heard.get(timeout=10)
        say(step="changed", code=code, status=status)

        try:
            bus.request("android", "conformance.unknown", {})
            say(step="unknown", code=None)
        except BusError as e:
            say(step="unknown", code=e.code)

        frames = list(bus.frames)

    if len(sys.argv) > 3:
        sys.path.insert(0, sys.argv[3] + "/scripts")
        try:
            import wire_check

            contracts = wire_check.Contracts()
        except ImportError:
            say(step="checked", violations=None)
        else:
            # Its own record: its hello first, then what it read and sent.
            found = [m for _, _, m in wire_check.check(contracts, frames)]
            say(step="checked", violations=found)
    say(step="done")


if __name__ == "__main__":
    main()
