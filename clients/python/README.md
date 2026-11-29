# android_simulator (Python)

Drive the Android simulator's `--control stdio` channel from Python tests: commands and events, UI
helpers (labels as text or description, the n-th match, waiting for the screen to settle), the
app's errors without Play services' noise, the app's browser in every `--browser` mode (`Browser`),
and the devices the test plays: `GattPeripheral`, a Bluetooth LE peripheral, and `RfcommPeer`, a
classic Bluetooth device's RFCOMM sockets. Standard library only; Python 3.9+.

```
pip install "git+https://github.com/yschimke/android-simulator#subdirectory=clients/python"
```

See [docs/TESTING.md](../../docs/TESTING.md). Tests: `python3 -m unittest discover -s tests`.
