#!/usr/bin/env bash
# Builds the host Flutter engine for a Flutter APK: design/SIMULATOR_FLUTTER.md.
#
#   host-natives/flutter/spike.sh <app.apk> <out-dir>
#
# Prints <out-dir>/lib, which holds
#   libflutter.so         the shim (build.sh): FlutterJNI's natives;
#   libflutter_engine.so  Flutter's Linux embedder engine at the APK's engine revision;
#   icudtl.dat            ICU's data, copied out of the APK's libflutter.so.
# Run the APK with that directory first on the library path:
#   android-simulator app.apk --jvm-opt -Djava.library.path=<out-dir>/lib
#
# Needs: curl, unzip, python3, and what build.sh needs. The CLI does the same on its own for a
# Flutter APK (FlutterHostEngine); this is for running the simulator with --jvm-opt instead.
# Only Linux x86_64: Flutter publishes the embedder engine for linux-x64 alone.
set -euo pipefail

apk=${1:?usage: spike.sh <app.apk> <out-dir>}
out=${2:?usage: spike.sh <app.apk> <out-dir>}
here=$(cd "$(dirname "$0")" && pwd)
cache=${FLUTTER_HOST_CACHE:-${XDG_CACHE_HOME:-$HOME/.cache}/android-simulator/flutter-host}
storage=${FLUTTER_STORAGE_BASE_URL:-https://storage.googleapis.com}

if [[ $(uname -s) != Linux || $(uname -m) != x86_64 ]]; then
  echo "spike.sh: Flutter publishes its embedder engine for Linux x86_64 only" >&2
  exit 1
fi

work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

# The engine revision is in the APK's libflutter.so, as a 40-hex string; the one Flutter's
# storage has an embedder engine for is it.
lib=$(unzip -Z1 "$apk" 'lib/*/libflutter.so' 2>/dev/null | head -1 || true)
if [[ -z $lib ]]; then
  echo "spike.sh: $apk has no libflutter.so; is it a Flutter app?" >&2
  exit 1
fi
unzip -o -q "$apk" "$lib" -d "$work"
engine=${FLUTTER_ENGINE_REVISION:-}
if [[ -z $engine ]]; then
  for candidate in $(strings -n 40 "$work/$lib" | grep -E '^[0-9a-f]{40}$' | sort -u); do
    if curl -sfI "$storage/flutter_infra_release/flutter/$candidate/linux-x64/linux-x64-embedder.zip" >/dev/null; then
      engine=$candidate
      break
    fi
  done
fi
if [[ -z $engine ]]; then
  echo "spike.sh: no published Linux embedder engine matches $apk's libflutter.so" >&2
  exit 1
fi
echo "engine revision $engine" >&2

engine_dir=$cache/$engine
if [[ ! -f $engine_dir/libflutter_engine.so ]]; then
  mkdir -p "$engine_dir"
  curl -sfSLo "$work/embedder.zip" "$storage/flutter_infra_release/flutter/$engine/linux-x64/linux-x64-embedder.zip"
  unzip -o -q "$work/embedder.zip" libflutter_engine.so -d "$engine_dir"
fi

mkdir -p "$out/lib"
cp "$engine_dir/libflutter_engine.so" "$out/lib/"
# ICU's data, which the Android engine links into libflutter.so: copied out by its symbols.
python3 - "$work/$lib" "$out/lib/icudtl.dat" <<'PY'
import struct, sys
data = open(sys.argv[1], "rb").read()
shoff, = struct.unpack_from("<Q", data, 0x28)
shentsize, shnum = struct.unpack_from("<HH", data, 0x3A)
sections = [struct.unpack_from("<IIQQQQIIQQ", data, shoff + i * shentsize) for i in range(shnum)]
symbols = {}
for s in sections:
    if s[1] != 11:  # SHT_DYNSYM
        continue
    strtab = sections[s[6]]
    for off in range(s[4], s[4] + s[5], 24):
        name, _, _, _, value, _ = struct.unpack_from("<IBBHQQ", data, off)
        end = data.index(b"\0", strtab[4] + name)
        symbols[data[strtab[4] + name:end].decode()] = value
start, size = symbols["_binary_icudtl_dat_start"], symbols["_binary_icudtl_dat_size"]
for s in sections:
    if s[1] != 8 and s[3] <= start < s[3] + s[5]:  # not SHT_NOBITS
        offset = start - s[3] + s[4]
        open(sys.argv[2], "wb").write(data[offset:offset + size])
        break
PY
"$here/build.sh" "$out/lib" >/dev/null
echo "$out/lib"
