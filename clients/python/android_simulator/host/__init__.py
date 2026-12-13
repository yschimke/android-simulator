"""Host passthrough: real devices on the machine running the simulator, passed through to it.

Each is a [peer](docs/SIMULATOR.md#peers) a fixture starts:

- `android_simulator.host.usb`: a USB drive mounted on the host, plugged into the simulated phone
  with its own vendor and product ids, label and filesystem UUID, and unplugged when it goes.
- `android_simulator.host.bluetooth`: a classic Bluetooth device's RFCOMM channel, relayed between
  the app and the real device, with every frame recorded.

Linux only for now: sysfs and the mount table for USB, BlueZ's RFCOMM sockets for Bluetooth.
"""
