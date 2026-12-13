"""Stand-ins for the host's hardware, so a passthrough is tested without it: a USB drive in a fake
sysfs, mount table and /dev/disk ([FakeUsbHost]), and a Bluetooth device's RFCOMM service on TCP
([TcpDevice]).

    host = FakeUsbHost(tmp)                       # a SWIM PRO drive, not yet plugged in
    drive = DrivePassthrough(sim, "05E3", "0761", **host.where())
    host.plug_in(); drive.sync()                  # the simulated phone has it
    (host.mount_dir / "Music").mkdir()            # its files are the host directory's

    device = TcpDevice(lambda data: b"ack")       # answers each write
    RfcommPassthrough(sim, address, tcp_transport(device.address)).attach()
"""
from __future__ import annotations

import socket
import threading
import time
from pathlib import Path
from typing import Callable


class FakeUsbHost:
    """A Linux host with one USB drive (by default the OpenSwim Pro's, Genesys Logic 05E3:0761
    "SWIM PRO") on port 1-2 (or behind a hub), partition sdb1, and a root hub without storage."""

    def __init__(self, root: Path | str, vendor: str = "05e3", product_id: str = "0761",
                 manufacturer: str = "Genesys Logic", product: str = "SWIM PRO", serial: str = "000000001206",
                 behind_hub: bool = False) -> None:
        """[behind_hub]: the drive is plugged into a hub (1-1, Genesys Logic's 05E3:0610) at 1-1.2,
        so its sysfs directory is inside the hub's, as on a real host."""
        self.root = Path(root)
        self.root.mkdir(parents=True, exist_ok=True)
        self.sys = self.root / "sys"
        self.mounts = self.root / "mounts"
        self.dev_disk = self.root / "dev-disk"
        self.mounts.write_text("proc /proc proc rw 0 0\n/dev/nvme0n1p2 / ext4 rw 0 0\n")
        for d in ("by-uuid", "by-label"):
            (self.dev_disk / d).mkdir(parents=True)
        self._device("usb1", "1d6b", "0002", product="xHCI Host Controller")
        if behind_hub:
            hub = self._device("1-1", "05e3", "0610", product="USB2.1 Hub")
            self.port = "1-1.2"
            self.device = self._device(self.port, vendor, product_id, under=hub, manufacturer=manufacturer,
                                       product=product, serial=serial)
        else:
            self.port = "1-2"
            self.device = self._device("1-2", vendor, product_id, manufacturer=manufacturer, product=product,
                                       serial=serial)
        self.mount_dir = self.root / "media" / product

    def _device(self, name: str, vendor: str, product_id: str, under: Path | None = None, **attrs: str) -> Path:
        real = (under or self.sys / "devices" / "pci0000:00") / name
        real.mkdir(parents=True)
        (real / "idVendor").write_text(vendor + "\n")
        (real / "idProduct").write_text(product_id + "\n")
        for key, value in attrs.items():
            (real / key).write_text(value + "\n")
        link = self.sys / "bus" / "usb" / "devices" / name
        link.parent.mkdir(parents=True, exist_ok=True)
        link.symlink_to(real)
        return real

    def plug_in(self, uuid: str = "1a2b-3c4d", label: str = "SWIM PRO") -> None:
        """The drive is plugged in and its FAT partition mounted at [mount_dir], as udisks does."""
        block = self.device / f"{self.port}:1.0" / "host6" / "target6:0:0" / "6:0:0:0" / "block" / "sdb"
        (block / "sdb1").mkdir(parents=True, exist_ok=True)
        self.mount_dir.mkdir(parents=True, exist_ok=True)
        escaped = str(self.mount_dir).replace(" ", "\\040")
        self.mounts.write_text(self.mounts.read_text() + f"/dev/sdb1 {escaped} vfat rw 0 0\n")
        for d in ("by-uuid", "by-label"):
            for old in (self.dev_disk / d).iterdir():
                old.unlink()
        (self.dev_disk / "by-uuid" / uuid.upper()).symlink_to("../../sdb1")
        (self.dev_disk / "by-label" / label.replace(" ", "\\x20")).symlink_to("../../sdb1")

    def unplug(self) -> None:
        self.mounts.write_text("".join(l + "\n" for l in self.mounts.read_text().splitlines() if "sdb1" not in l))

    def where(self) -> dict:
        """`find_drives` / `DrivePassthrough` arguments that look at this host."""
        return {"sys_root": str(self.sys), "mounts": str(self.mounts), "dev_disk": str(self.dev_disk)}


class TcpDevice:
    """A device's RFCOMM service on a local TCP port: each chunk a connection receives is passed to
    [answer], and what it returns (if anything) is sent back. `received` has every chunk,
    `connections` every connection; [hang_up] ends them from the device's side."""

    def __init__(self, answer: Callable[[bytes], bytes | None] = lambda data: None, accept_delay: float = 0.0) -> None:
        self.answer = answer
        self.accept_delay = accept_delay
        self.server = socket.create_server(("127.0.0.1", 0))
        self.port = self.server.getsockname()[1]
        self.received: list[bytes] = []
        self.connections: list[socket.socket] = []
        self.accepted = threading.Event()
        threading.Thread(target=self._serve, name="tcp-device", daemon=True).start()

    @property
    def address(self) -> str:
        """The `--transport` / `tcp_transport` spec: `tcp:127.0.0.1:<port>`."""
        return f"tcp:127.0.0.1:{self.port}"

    def _serve(self) -> None:
        while True:
            try:
                conn, _ = self.server.accept()
            except OSError:
                return
            time.sleep(self.accept_delay)
            self.connections.append(conn)
            self.accepted.set()
            threading.Thread(target=self._talk, args=(conn,), daemon=True).start()

    def _talk(self, conn: socket.socket) -> None:
        while True:
            try:
                data = conn.recv(4096)
            except OSError:
                return
            if not data:
                return
            self.received.append(data)
            reply = self.answer(data)
            if reply:
                conn.sendall(reply)

    def hang_up(self) -> None:
        for c in self.connections:
            try:
                c.shutdown(socket.SHUT_RDWR)
                c.close()
            except OSError:
                pass

    def close(self) -> None:
        try:
            self.server.shutdown(socket.SHUT_RDWR)
        except OSError:
            pass
        self.server.close()
        self.hang_up()
