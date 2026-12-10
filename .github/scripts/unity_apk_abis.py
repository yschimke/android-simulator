#!/usr/bin/env python3
"""Lists the native-library ABIs of APKs and split sets, and picks one the simulator can run as Unity.

    unity_apk_abis.py <file>... [--summary <markdown file>]

Each file is an APK, or a split set (.xapk, .apkm, .apks, a zip of APKs): for a split set the ABIs
are those of every APK inside it (`split_config.x86_64.apk` holds the x86_64 libraries). For each
it prints the ABIs that have libraries and those that have `libunity.so`, and appends the same as a
Markdown list item to `--summary` (GitHub's step summary). The last line of output is the first
file with an x86_64 `libunity.so`, or nothing; the exit code is 0 when there is one, else 1.

Standard library only.
"""

from __future__ import annotations

import argparse
import io
import sys
import zipfile


def abis(archive: zipfile.ZipFile) -> tuple[set[str], set[str]]:
    """(ABIs with any library, ABIs with libunity.so), nested APKs included."""
    libs, unity = set(), set()
    for name in archive.namelist():
        parts = name.split("/")
        if len(parts) == 3 and parts[0] == "lib" and parts[2].endswith(".so"):
            libs.add(parts[1])
            if parts[2] == "libunity.so":
                unity.add(parts[1])
        elif name.endswith(".apk"):
            # At the root of an .xapk or .apkm, under splits/ or standalones/ in an .apks.
            with zipfile.ZipFile(io.BytesIO(archive.read(name))) as inner:
                inner_libs, inner_unity = abis(inner)
                libs |= inner_libs
                unity |= inner_unity
    return libs, unity


def main() -> int:
    ap = argparse.ArgumentParser(description=__doc__.split("\n\n")[0])
    ap.add_argument("files", nargs="+")
    ap.add_argument("--summary")
    args = ap.parse_args()
    chosen = ""
    lines = []
    for path in args.files:
        try:
            with zipfile.ZipFile(path) as archive:
                libs, unity = abis(archive)
        except (OSError, zipfile.BadZipFile) as error:
            lines.append(f"- `{path}`: not readable ({error})")
            continue
        lines.append(
            f"- `{path}`: ABIs {', '.join(sorted(libs)) or 'none'}; "
            f"libunity.so in {', '.join(sorted(unity)) or 'none'}"
        )
        if not chosen and "x86_64" in unity:
            chosen = path
    print("\n".join(lines))
    if args.summary:
        with open(args.summary, "a", encoding="utf-8") as summary:
            summary.write("\n".join(lines) + "\n")
    print(chosen)
    return 0 if chosen else 1


if __name__ == "__main__":
    sys.exit(main())
