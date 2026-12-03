"""Readies an APK's own bionic libraries for glibc's dynamic linker, against build.sh's libc.so.

    rewrite.py <shim libc.so> <out dir> <lib.so>...

An Android library imports the C library's symbols at bionic's version (`memcpy@LIBC`), and
glibc's linker binds a versioned import only to a definition of that version. Each import from
libc.so, libm.so or libdl.so that the shim does not define has its version cleared, so it binds to
glibc's own; one the shim defines (bionic's own, or one the two C libraries differ on) is
pointed at the library's `LIBC` need, which the shim's definitions carry. Every version need on
those three is made weak, so a version the shim does not define (LIBC_N, LIBC_O, ...) is no
error. Nothing else changes: the edits are to `.gnu.version` and `.gnu.version_r` in place.
"""

from __future__ import annotations

import shutil
import struct
import sys
from pathlib import Path

SHT_DYNSYM = 11
SHT_GNU_VERNEED = 0x6FFFFFFE
SHT_GNU_VERSYM = 0x6FFFFFFF
VER_FLG_WEAK = 0x2
BIONIC = {"libc.so", "libm.so", "libdl.so"}


class Elf:
    def __init__(self, data: bytearray):
        if data[:4] != b"\x7fELF" or data[4] != 2 or data[5] != 1:
            raise ValueError("not a 64-bit little-endian ELF")
        self.data = data
        shoff, = struct.unpack_from("<Q", data, 0x28)
        shentsize, shnum = struct.unpack_from("<HH", data, 0x3A)
        self.sections = []
        for i in range(shnum):
            name, kind, _flags, _addr, offset, size, link, _info, _align, entsize = struct.unpack_from(
                "<IIQQQQIIQQ", data, shoff + i * shentsize
            )
            self.sections.append({"type": kind, "offset": offset, "size": size, "link": link, "entsize": entsize})

    def section(self, kind: int):
        return next((s for s in self.sections if s["type"] == kind), None)

    def string(self, table: dict, offset: int) -> str:
        start = table["offset"] + offset
        return self.data[start : self.data.index(0, start)].decode()


def shim_symbols(libc: Path) -> set[str]:
    """The names the shim defines at version LIBC (all it exports)."""
    elf = Elf(bytearray(libc.read_bytes()))
    dynsym = elf.section(SHT_DYNSYM)
    strtab = elf.sections[dynsym["link"]]
    names = set()
    for i in range(1, dynsym["size"] // 24):
        st_name, _info, _other, shndx = struct.unpack_from("<IBBH", elf.data, dynsym["offset"] + i * 24)
        if shndx != 0:
            names.add(elf.string(strtab, st_name))
    return names


def rewrite(data: bytearray, keep: set[str]) -> dict[str, int]:
    elf = Elf(data)
    dynsym, versym, verneed = elf.section(SHT_DYNSYM), elf.section(SHT_GNU_VERSYM), elf.section(SHT_GNU_VERNEED)
    counts = {"cleared": 0, "kept": 0}
    if not (dynsym and versym and verneed):
        return counts
    strtab = elf.sections[dynsym["link"]]

    # Version index -> (file, version name); weaken every need on bionic's three; find LIBC's index.
    versions: dict[int, tuple[str, str]] = {}
    libc_index = None
    at = verneed["offset"]
    while True:
        _ver, cnt, file_off, aux_off, next_off = struct.unpack_from("<HHIII", data, at)
        file = elf.string(strtab, file_off)
        aux = at + aux_off
        for _ in range(cnt):
            _hash, flags, other, name_off, aux_next = struct.unpack_from("<IHHII", data, aux)
            name = elf.string(strtab, name_off)
            versions[other] = (file, name)
            if file in BIONIC:
                struct.pack_into("<H", data, aux + 4, flags | VER_FLG_WEAK)
                if file == "libc.so" and name == "LIBC":
                    libc_index = other
            if not aux_next:
                break
            aux += aux_next
        if not next_off:
            break
        at += next_off

    for i in range(1, dynsym["size"] // 24):
        st_name, _info, _other, shndx = struct.unpack_from("<IBBH", data, dynsym["offset"] + i * 24)
        slot = versym["offset"] + i * 2
        index, = struct.unpack_from("<H", data, slot)
        if shndx != 0 or (index & 0x7FFF) not in versions:
            continue
        file, _version = versions[index & 0x7FFF]
        if file not in BIONIC:
            continue
        name = elf.string(strtab, st_name)
        if name in keep:
            if libc_index is None:
                raise ValueError(f"{name} is the shim's, and no LIBC need on libc.so to bind it at")
            struct.pack_into("<H", data, slot, libc_index)
            counts["kept"] += 1
        else:
            struct.pack_into("<H", data, slot, 1)  # VER_NDX_GLOBAL: any default definition
            counts["cleared"] += 1
    return counts


def main() -> None:
    libc, out, libs = Path(sys.argv[1]), Path(sys.argv[2]), [Path(p) for p in sys.argv[3:]]
    keep = shim_symbols(libc)
    out.mkdir(parents=True, exist_ok=True)
    for lib in libs:
        data = bytearray(lib.read_bytes())
        counts = rewrite(data, keep)
        target = out / lib.name
        target.write_bytes(data)
        shutil.copymode(lib, target)
        print(f"{lib.name}: {counts['cleared']} cleared, {counts['kept']} bound to the shim")


if __name__ == "__main__":
    main()
