#!/usr/bin/env python3
"""The ELF loader's copies of apksim's files are byte for byte what sources.sha256 records, so that
a sync (host-natives/elfloader/sync.sh) never has to merge: a change of ours belongs in simulator.c
or a stand-in class beside the copies."""

from __future__ import annotations

import hashlib
import re
import unittest
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
LOADER = ROOT / "host-natives" / "elfloader"


class ElfLoaderSourcesTest(unittest.TestCase):
    def setUp(self) -> None:
        lines = (LOADER / "sources.sha256").read_text().splitlines()
        self.header = [line for line in lines if line.startswith("#")]
        self.sums = dict(
            reversed(line.split(maxsplit=1)) for line in lines if not line.startswith("#")
        )

    def test_names_the_commit(self) -> None:
        self.assertRegex("\n".join(self.header), re.compile(r"^# commit [0-9a-f]{40}$", re.M))

    def test_copies_are_unmodified(self) -> None:
        for path, expected in self.sums.items():
            with self.subTest(path):
                actual = hashlib.sha256((ROOT / path).read_bytes()).hexdigest()
                self.assertEqual(actual, expected, f"{path} differs from apksim's")

    def test_every_native_copy_is_recorded(self) -> None:
        copies = {
            p.relative_to(ROOT).as_posix()
            for p in (LOADER / "upstream").rglob("*")
            if p.is_file()
        }
        self.assertEqual(copies - set(self.sums), set())


if __name__ == "__main__":
    unittest.main()
