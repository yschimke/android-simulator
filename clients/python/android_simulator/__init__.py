"""Python client for the Android simulator's `--control stdio` channel: the session driver, UI
helpers, the app's browser and reusable device peers (Bluetooth LE peripherals, RFCOMM devices).
See README.md."""

from .browser import Browser
from .commands import Commands
from .peripherals import Characteristic, GattPeripheral, Received, RfcommData, RfcommPeer
from .simulator import PLAY_SERVICES_NOISE, Simulator, SimulatorError, default_cli

__all__ = [
    "Browser",
    "Characteristic",
    "Commands",
    "GattPeripheral",
    "PLAY_SERVICES_NOISE",
    "Received",
    "RfcommData",
    "RfcommPeer",
    "Simulator",
    "SimulatorError",
    "default_cli",
]
