#!/usr/bin/env bash
# Prints the release of this loader (.github/workflows/elfloader.yml): `elfloader-` and a hash of
# what it is built from, so a change to any of it is a new release.
set -euo pipefail
cd "$(dirname "$0")"
hash() { if command -v sha256sum >/dev/null; then sha256sum "$@"; else shasum -a 256 "$@"; fi; }
files="$(find . -type f \( -name '*.c' -o -name '*.h' -o -name '*.S' -o -name '*.inc' -o -name build.sh \) | LC_ALL=C sort)"
# shellcheck disable=SC2086 # none has a space
echo "elfloader-$(hash $files | hash | cut -c1-12)"
