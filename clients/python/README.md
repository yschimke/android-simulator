# android_simulator (Python)

Drive the Android simulator's `--control stdio` channel from Python tests: commands and events, UI
helpers (labels as text or description, the n-th match, waiting for the screen to settle), the
app's errors without Play services' noise, the app's browser in every `--browser` mode (`Browser`),
and the devices the test plays: `GattPeripheral`, a Bluetooth LE peripheral, and `RfcommPeer`, a
classic Bluetooth device's RFCOMM sockets. Standard library only; Python 3.9+.

```
pip install "git+https://github.com/yschimke/android-simulator#subdirectory=clients/python"
```

Every control-channel command is also a method, generated from the control channel's schema
(`docs/schema/android-simulator-control.schema.json`): `sim.commands.node_at(x=10, y=20)`,
`sim.commands.files(op="read", path="notes.txt")`. Arguments take Python's spelling (`textContains`
is `text_contains`, `from` is `from_`), and any other keyword is sent as it is.

A failing test's evidence: `android_simulator.testing.SimulatorTestCase` (unittest) and the pytest
plugin this package registers save the screen, the UI tree, logcat, the HTTP traffic and the
simulator's stderr tail to `$SIM_ARTIFACTS` (default `build/simulator/artifacts`) when a test with a
simulator fails, and `python3 -m android_simulator.testing discover …` is `python3 -m unittest`
with JUnit XML. `android_simulator/report.py` turns the JUnit XML and the evidence into a GitHub job
summary. The reusable workflow `yschimke/android-simulator/.github/workflows/simulator-tests.yml`
(from the release after 0.6.0) runs it all in CI.

`DeviceBusNode` is a node on a device's bus in plain Python, no Android and no JVM: it joins a
hub as an app process would (`sim-device-bus/1`), asks other nodes for ops, calls their binders and
exports binders they call back, with parcels as `binder-wire/1` items (`Parcel`). It is the bus's
conformance peer: `simulator/cli`'s `DeviceBusConformanceTest` runs it against a real hub and the
real world (`tests/conformance_peer.py`).

`android_simulator.host` passes the host's own devices through to the simulated phone, as peers
(Linux): a mounted USB drive (`host.usb`) and a paired Bluetooth device's RFCOMM services
(`host.bluetooth`, over BlueZ), each only once allowed on the host (`host.allow`). `host.fake`
stands in for both in tests. See
[the host's own devices](../../docs/SIMULATOR.md#the-hosts-own-devices).

See [docs/TESTING.md](../../docs/TESTING.md). Tests: `python3 -m unittest discover -s tests`.
