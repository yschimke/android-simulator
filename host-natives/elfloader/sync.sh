#!/usr/bin/env bash
# Takes the ELF loader's copied files from an apksim checkout again, and records what they were:
#
#   host-natives/elfloader/sync.sh <apksim checkout> [<commit>]      (default: origin/main)
#
# Every file listed here is copied byte for byte, so a sync is this and then whatever a build says:
# a new upstream file the build needs goes in `native`, and a new call of a copied Java class into
# the rest of apksim goes in a stand-in (simulator/aglose-apksim/NOTICE). README.md says what is
# left out. Writes sources.sha256, which host-natives/test_elfloader.py checks.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
from="$1"
commit="$(git -C "$from" rev-parse --verify "${2:-origin/main}^{commit}")"

native=(elfloader.c elfloader.h bionic.c bionic_common.c bionic_libc.c bionic_sys.c bionic_wchar.c
  bionic_net.c bionic_events.c bionic_inotify.c bionic_signals.c sharedmem.c jnibridge.c
  jniclasses.h jninames.h jnigraphics.c assets.c alooper.c atrace.c
  crashnotes.c rawsyscalls.c native_census.h ndk_returns.h gles_abi.h linux/bionic_linux.c
  linux/jnibridge_linux.c)
java=(ElfLoader HostOs JniNames NativeAssets NativeBitmaps NativeLoopers NativeTrace)

# A Mac has shasum rather than sha256sum.
sha256=sha256sum
command -v sha256sum > /dev/null || sha256="shasum -a 256"
sums="$(mktemp)"
trap 'rm -f "$sums"' EXIT
{
  echo "# Unmodified copies from https://github.com/aglose/apksim (Apache-2.0), written by sync.sh."
  echo "# commit $commit"
} > "$sums"
copy() {
  mkdir -p "$(dirname "$root/$2")"
  git -C "$from" show "$commit:$1" > "$root/$2"
  (cd "$root" && $sha256 "$2") >> "$sums"
}
copy LICENSE host-natives/elfloader/upstream/LICENSE
for f in "${native[@]}"; do copy "native/$f" "host-natives/elfloader/upstream/$f"; done
for c in "${java[@]}"; do
  copy "runtime/src/main/java/dev/apksim/$c.java" \
    "simulator/aglose-apksim/src/main/java/dev/apksim/$c.java"
done
cp "$sums" "$here/sources.sha256"
echo "copied $((1 + ${#native[@]} + ${#java[@]})) files at $commit"
