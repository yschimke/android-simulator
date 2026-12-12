"""Python client for the Android simulator's `--control stdio` channel: the session driver, UI
helpers, the app's browser and reusable device peers (Bluetooth LE peripherals, RFCOMM devices),
and a plain-Python node on a device bus (DeviceBusNode). See README.md."""

from .browser import Browser
from .commands import Commands
from .devicebus import BusError, DeviceBusNode, Parcel
from .peripherals import Characteristic, GattPeripheral, Received, RfcommData, RfcommPeer
from .simulator import PLAY_SERVICES_NOISE, Simulator, SimulatorError, default_cli

__all__ = [
    "Browser",
    "BusError",
    "Characteristic",
    "Commands",
    "DeviceBusNode",
    "GattPeripheral",
    "PLAY_SERVICES_NOISE",
    "Parcel",
    "Received",
    "RfcommData",
    "RfcommPeer",
    "Simulator",
    "SimulatorError",
    "default_cli",
]
