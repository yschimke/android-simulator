"""The host devices you have let the simulator use: nothing on the host is passed through until it
is listed here, whatever a fixture asks for. A fixture can come from any repository; this list is
yours, on this machine, and only you change it.

    python3 -m android_simulator.host.allow usb 05E3:0761            # that drive, any serial
    python3 -m android_simulator.host.allow usb 05E3:0761 --serial 000000001206
    python3 -m android_simulator.host.allow bluetooth A4:C1:38:00:5A:02
    python3 -m android_simulator.host.allow --list
    python3 -m android_simulator.host.allow --revoke bluetooth A4:C1:38:00:5A:02

The list is `~/.config/android-simulator/host-devices.json` (`$XDG_CONFIG_HOME` honoured), or the
file `$ANDROID_SIMULATOR_HOST_DEVICES` names:

    {"usb": [{"vendorId": "05E3", "productId": "0761", "serial": "000000001206"}],
     "bluetooth": ["A4:C1:38:00:5A:02"]}
"""
from __future__ import annotations

import argparse
import json
import os
import sys
from pathlib import Path

ENV = "ANDROID_SIMULATOR_HOST_DEVICES"


def default_path() -> Path:
    if os.environ.get(ENV):
        return Path(os.environ[ENV])
    config = os.environ.get("XDG_CONFIG_HOME") or os.path.join(os.path.expanduser("~"), ".config")
    return Path(config) / "android-simulator" / "host-devices.json"


def _ids(text: str) -> tuple[str, str]:
    vendor, _, product = text.partition(":")
    if not product:
        raise argparse.ArgumentTypeError(f"{text}: expected VENDOR:PRODUCT, hex (05E3:0761)")
    return f"{int(vendor, 16):04X}", f"{int(product, 16):04X}"


class Allowlist:
    """The devices the user allowed, read from [path] (an absent file allows nothing)."""

    def __init__(self, path: Path | str | None = None) -> None:
        self.path = Path(path) if path else default_path()
        try:
            data = json.loads(self.path.read_text())
        except FileNotFoundError:
            data = {}
        self.usb: list[dict] = [
            {k: str(v).upper() for k, v in e.items() if k in ("vendorId", "productId", "serial")}
            for e in data.get("usb", [])
        ]
        self.bluetooth: list[str] = [str(a).upper() for a in data.get("bluetooth", [])]

    def allows_usb(self, vendor_id: int, product_id: int, serial: str | None) -> bool:
        for e in self.usb:
            if e.get("vendorId") != f"{vendor_id:04X}" or e.get("productId") != f"{product_id:04X}":
                continue
            if "serial" in e and e["serial"] != (serial or "").upper():
                continue
            return True
        return False

    def allows_bluetooth(self, address: str) -> bool:
        return address.upper() in self.bluetooth

    def save(self) -> None:
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.path.write_text(json.dumps({"usb": self.usb, "bluetooth": self.bluetooth}, indent=2) + "\n")


def how_to_allow(kind: str, what: str) -> str:
    return f"not allowed on this host: python3 -m android_simulator.host.allow {kind} {what}  ({default_path()})"


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("kind", nargs="?", choices=["usb", "bluetooth"])
    parser.add_argument("device", nargs="?", help="usb: VENDOR:PRODUCT (05E3:0761); bluetooth: the address")
    parser.add_argument("--serial", help="usb: only the drive with this serial")
    parser.add_argument("--revoke", action="store_true", help="take the device off the list")
    parser.add_argument("--list", action="store_true", help="show the list")
    args = parser.parse_args(argv)
    allow = Allowlist()
    if args.list or not args.kind:
        print(f"{allow.path}:")
        for e in allow.usb:
            print(f"  usb {e['vendorId']}:{e['productId']}" + (f" serial {e['serial']}" if "serial" in e else ""))
        for a in allow.bluetooth:
            print(f"  bluetooth {a}")
        if not allow.usb and not allow.bluetooth:
            print("  nothing: no host device is passed through")
        return
    if not args.device:
        parser.error("which device?")
    if args.kind == "usb":
        vendor, product = _ids(args.device)
        entry = {"vendorId": vendor, "productId": product}
        if args.serial:
            entry["serial"] = args.serial.upper()
        allow.usb = [e for e in allow.usb if e != entry]
        if not args.revoke:
            allow.usb.append(entry)
    else:
        address = args.device.upper()
        allow.bluetooth = [a for a in allow.bluetooth if a != address]
        if not args.revoke:
            allow.bluetooth.append(address)
    allow.save()
    print(f"{'revoked' if args.revoke else 'allowed'} {args.kind} {args.device} in {allow.path}", file=sys.stderr)


if __name__ == "__main__":
    main()
