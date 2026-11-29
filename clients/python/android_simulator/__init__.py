"""Python client for the Android simulator's `--control stdio` channel: the session driver, UI
helpers and reusable device peers (Bluetooth LE peripherals). See README.md."""

from .peripherals import Characteristic, GattPeripheral, Received
from .simulator import PLAY_SERVICES_NOISE, Simulator, SimulatorError, default_cli

__all__ = [
    "Characteristic",
    "GattPeripheral",
    "PLAY_SERVICES_NOISE",
    "Received",
    "Simulator",
    "SimulatorError",
    "default_cli",
]
