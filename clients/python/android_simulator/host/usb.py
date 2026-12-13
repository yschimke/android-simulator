"""A USB drive on the host, passed through to the simulator: plugged into the simulated phone when
it is mounted here, unplugged when it goes.

The simulated phone sees what a real one would: the drive's vendor and product ids, manufacturer,
product and serial (`UsbManager`), a removable volume with the filesystem's own UUID and label
(`StorageManager`, `/storage/<UUID>` documents), backed by the directory the host mounted it on.
A FAT volume's UUID is its serial, `1A2B-3C4D`, as Android reports it, so a folder the app was
granted on a real phone (`content://…/tree/1A2B-3C4D%3AMusic`) is the same folder here.

What the app writes goes to the real drive.

As a peer, from a fixture:

    peer:
      - name: drive
        command: [python3, -m, android_simulator.host.usb, --vendor, "05E3", --product, "0761"]  # quoted: YAML reads 05E3 as 5000
        events: [ready]

Only a drive you have allowed on this host is passed through, whatever the fixture asks for:
`python3 -m android_simulator.host.allow usb 05E3:0761` (see `android_simulator.host.allow`).

Linux only: the drive is found under /sys/bus/usb/devices, its partitions' mounts in
/proc/self/mounts, and its UUID and label under /dev/disk/by-uuid and /dev/disk/by-label.
"""
from __future__ import annotations

import argparse
import os
import re
import sys
import time
from dataclasses import dataclass
from pathlib import Path

from .allow import Allowlist, how_to_allow


@dataclass(frozen=True)
class HostDrive:
    """A USB mass-storage device on the host with a mounted filesystem."""

    vendor_id: int
    product_id: int
    manufacturer: str | None
    product: str | None
    serial: str | None
    usb_path: str  # sysfs name, `1-2`: which port it is on
    block: str  # the mounted partition, `sdb1`
    mount: str  # where the host mounted it
    uuid: str | None  # the filesystem's, `1A2B-3C4D` for FAT
    label: str | None  # the filesystem's

    def attach(self) -> dict:
        """The `usb attach` arguments that plug this drive into the simulated phone."""
        args: dict = {"op": "attach", "vendorId": f"{self.vendor_id:04X}", "productId": f"{self.product_id:04X}"}
        for key, value in (("manufacturer", self.manufacturer), ("product", self.product), ("serial", self.serial)):
            if value:
                args[key] = value
        storage: dict = {"dir": self.mount, "label": self.label or self.product or "USB drive"}
        uuid = android_uuid(self.uuid)
        if uuid:
            storage["uuid"] = uuid
        args["storage"] = storage
        return args

    def detach(self) -> dict:
        return {"op": "detach", "vendorId": f"{self.vendor_id:04X}", "productId": f"{self.product_id:04X}"}


def android_uuid(uuid: str | None) -> str | None:
    """The volume UUID as Android names it: a FAT or exFAT serial, `1a2b-3c4d` → `1A2B-3C4D`; an
    NTFS or ext4 one as it is. None when the filesystem has none."""
    if not uuid:
        return None
    return uuid.upper() if len(uuid) == 9 and uuid[4] == "-" else uuid


def _read(path: Path) -> str | None:
    try:
        return path.read_text().strip() or None
    except OSError:
        return None


def _unescape_mount(field: str) -> str:
    """A /proc/mounts field: spaces and the like as octal escapes, `\\040`."""
    out, i = [], 0
    while i < len(field):
        if field[i] == "\\" and i + 3 < len(field) and field[i + 1 : i + 4].isdigit():
            out.append(chr(int(field[i + 1 : i + 4], 8)))
            i += 4
        else:
            out.append(field[i])
            i += 1
    return "".join(out)


def _unescape_udev(name: str) -> str:
    """A /dev/disk/by-label name: udev writes each unsafe byte as `\\xNN` (a space as `\\x20`) and
    keeps valid UTF-8 (`音楽\\x20Drive`), so the escapes are bytes of the UTF-8 label."""
    if "\\x" not in name:
        return name
    out = bytearray()
    for i, part in enumerate(re.split(r"\\x([0-9a-fA-F]{2})", name)):
        out += bytes([int(part, 16)]) if i % 2 else part.encode("utf-8", "surrogateescape")
    return out.decode("utf-8", "replace")


def _links(directory: Path) -> dict[str, str]:
    """`/dev/disk/by-uuid` and the like: block device name → the link's name."""
    out: dict[str, str] = {}
    try:
        for link in directory.iterdir():
            try:
                out[Path(os.readlink(link)).name] = link.name
            except OSError:
                continue
    except OSError:
        pass
    return out


def _owner(path: Path, sysfs: Path) -> Path | None:
    """The nearest USB device (a directory with `idVendor`) above [path] in sysfs."""
    for parent in path.parents:
        if (parent / "idVendor").is_file():
            return parent
        if parent == sysfs or parent == parent.parent:
            return None
    return None


def find_drives(
    sys_root: str = "/sys",
    mounts: str = "/proc/self/mounts",
    dev_disk: str = "/dev/disk",
) -> list[HostDrive]:
    """The USB drives on the host with a mounted partition, one per mounted partition."""
    sysfs = Path(sys_root)
    mounted: dict[str, str] = {}
    try:
        for line in Path(mounts).read_text().splitlines():
            fields = line.split()
            if len(fields) >= 2 and fields[0].startswith("/dev/"):
                mounted.setdefault(Path(fields[0]).name, _unescape_mount(fields[1]))
    except OSError:
        return []
    uuids = _links(Path(dev_disk) / "by-uuid")
    labels = _links(Path(dev_disk) / "by-label")
    drives = []
    usb = sysfs / "bus" / "usb" / "devices"
    for device in sorted(usb.glob("*")) if usb.is_dir() else []:
        vendor, product = _read(device / "idVendor"), _read(device / "idProduct")
        if not vendor or not product:
            continue  # an interface, not a device
        real = device.resolve()
        for block in sorted(real.glob("**/block/*")):
            if _owner(block, sysfs) != real:
                continue  # a drive behind this hub (or controller): its own device lists it
            # The disk and its partitions: `sdb`, `sdb/sdb1`.
            for part in [block, *sorted(p for p in block.iterdir() if p.is_dir() and p.name.startswith(block.name))]:
                if part.name not in mounted:
                    continue
                drives.append(
                    HostDrive(
                        vendor_id=int(vendor, 16),
                        product_id=int(product, 16),
                        manufacturer=_read(device / "manufacturer"),
                        product=_read(device / "product"),
                        serial=_read(device / "serial"),
                        usb_path=device.name,
                        block=part.name,
                        mount=mounted[part.name],
                        uuid=uuids.get(part.name),
                        label=_unescape_udev(labels[part.name]) if part.name in labels else None,
                    )
                )
    return drives


class DrivePassthrough:
    """Keeps the simulated phone's USB in step with the host's: [sync] plugs in a matching drive
    that has been mounted and unplugs one that has gone."""

    def __init__(self, sim, vendor_id: int | str, product_id: int | str, allow: Allowlist | None = None,
                 **where) -> None:
        """[vendor_id] and [product_id] as numbers or hex (`"05E3"`): the one drive the fixture asks
        for. It is passed through only if [allow] (the user's list, by default) has it too."""
        if vendor_id is None or product_id is None:
            raise ValueError("a drive's vendor and product ids are needed: no host drive is passed through by default")
        self.sim = sim
        self.vendor_id = _hex(vendor_id) if isinstance(vendor_id, str) else vendor_id
        self.product_id = _hex(product_id) if isinstance(product_id, str) else product_id
        self._allow = allow  # None: the user's list, read again at each sync (allowed while running)
        self.allow = allow if allow is not None else Allowlist()
        self.where = where
        self.attached: HostDrive | None = None
        self._refused: set = set()

    def wanted(self, drive: HostDrive) -> bool:
        if (drive.vendor_id, drive.product_id) != (self.vendor_id, self.product_id):
            return False
        if self.allow.allows_usb(drive.vendor_id, drive.product_id, drive.serial):
            return True
        key = (drive.vendor_id, drive.product_id, drive.serial)
        if key not in self._refused:  # said once per drive, not every poll
            self._refused.add(key)
            print(f"{drive.product or drive.usb_path}: "
                  + how_to_allow("usb", f"{drive.vendor_id:04X}:{drive.product_id:04X}"), file=sys.stderr)
        return False

    def sync(self) -> None:
        if self._allow is None:
            self.allow = Allowlist()
        drive = next((d for d in find_drives(**self.where) if self.wanted(d)), None)
        if drive == self.attached:
            return
        if self.attached is not None:
            self.sim.cmd("usb", **self.attached.detach())
            print(f"unplugged {self.attached.product or self.attached.usb_path}", file=sys.stderr)
            self.attached = None
        if drive is not None:
            self.sim.cmd("usb", **drive.attach())
            self.attached = drive
            print(
                f"plugged in {drive.product or drive.usb_path} ({drive.vendor_id:04X}:{drive.product_id:04X}),"
                f" {drive.label or '?'} {android_uuid(drive.uuid) or '?'} at {drive.mount}",
                file=sys.stderr,
            )

    def run(self, interval: float = 1.0, stop=lambda: False) -> None:
        while not stop():
            try:
                self.sync()
            except Exception as e:  # noqa: BLE001: a failed command is logged, the next poll retries
                print(f"usb passthrough: {e}", file=sys.stderr)
            time.sleep(interval)


def _hex(text: str) -> int:
    return int(text, 16)


def main(argv: list[str] | None = None) -> None:
    parser = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    parser.add_argument("--vendor", type=_hex, help="USB vendor id, hex (05E3); needed but for --list")
    parser.add_argument("--product", type=_hex, help="USB product id, hex (0761); needed but for --list")
    parser.add_argument("--interval", type=float, default=1.0, help="seconds between looks")
    parser.add_argument("--list", action="store_true", help="list the host's mounted USB drives and exit")
    parser.add_argument("--sys-root", default="/sys", help=argparse.SUPPRESS)
    parser.add_argument("--mounts", default="/proc/self/mounts", help=argparse.SUPPRESS)
    parser.add_argument("--dev-disk", default="/dev/disk", help=argparse.SUPPRESS)
    args = parser.parse_args(argv)
    where = {"sys_root": args.sys_root, "mounts": args.mounts, "dev_disk": args.dev_disk}
    if args.list:
        for d in find_drives(**where):
            print(f"{d.vendor_id:04X}:{d.product_id:04X} {d.product or '?'} {d.label or '?'} "
                  f"{android_uuid(d.uuid) or '?'} {d.mount}")
        return
    if args.vendor is None or args.product is None:
        parser.error("--vendor and --product: the drive to pass through (see --list)")
    from android_simulator import Simulator

    sim = Simulator.peer()
    passthrough = DrivePassthrough(sim, args.vendor, args.product, **where)
    import threading

    threading.Thread(target=passthrough.run, kwargs={"interval": args.interval}, daemon=True).start()
    sim.serve()


if __name__ == "__main__":
    main()
