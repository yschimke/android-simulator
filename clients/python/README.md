# android_simulator (Python)

Drive the Android simulator's `--control stdio` channel from Python tests: commands and events, UI
helpers (labels as text or description, the n-th match, waiting for the screen to settle), the
app's errors without Play services' noise, the app's browser in every `--browser` mode (`Browser`),
and the devices the test plays: `GattPeripheral`, a Bluetooth LE peripheral, and `RfcommPeer`, a
classic Bluetooth device's RFCOMM sockets. Standard library only; Python 3.9+.

```
pip install "git+https://github.com/yschimke/android-simulator#subdirectory=clients/python"
```

A failing test's evidence: `android_simulator.testing.SimulatorTestCase` (unittest) and the pytest
plugin this package registers save the screen, the UI tree, logcat, the HTTP traffic and the
simulator's stderr tail to `$SIM_ARTIFACTS` (default `build/simulator/artifacts`) when a test with a
simulator fails, and `python3 -m android_simulator.testing discover …` is `python3 -m unittest`
with JUnit XML. `android_simulator/report.py` turns the JUnit XML and the evidence into a GitHub job
summary. The reusable workflow `yschimke/android-simulator/.github/workflows/simulator-tests.yml`
(from the release after 0.6.0) runs it all in CI.

See [docs/TESTING.md](../../docs/TESTING.md). Tests: `python3 -m unittest discover -s tests`.
