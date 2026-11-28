#!/usr/bin/env bash
# Drives samples/desktop in `android-simulator --desktop` with real desktop input, and prints what
# happened and how fast: see samples/desktop/README.md. Needs a display (or xvfb-run), JDK 21 for
# the simulator (COMPOSE_PREVIEW_SIMULATOR_JAVA) and the built CLI and APK:
#
#   ./gradlew :simulator-cli:installDist :samples:desktop:assembleDebug
#   xvfb-run -a -s "-screen 0 1400x900x24" samples/desktop/usability/run.sh [out-dir]
#
# The app's links go to a stand-in `xdg-open` that logs them, and its profile to a fresh directory,
# so a run never opens a browser or touches your own data.
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
out="$(mkdir -p "${1:-$root/build/desktop-usability}" && cd "${1:-$root/build/desktop-usability}" && pwd)"
cli="$root/simulator/cli/build/install/android-simulator/bin/android-simulator"
apk="$root/samples/desktop/build/outputs/apk/debug/desktop-debug.apk"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/bin"
printf '#!/bin/sh\necho "$@" >> "$OPENER_LOG"\n' > "$work/bin/xdg-open"
chmod +x "$work/bin/xdg-open"
export PATH="$work/bin:$PATH" OPENER_LOG="$out/opener.log" XDG_DATA_HOME="$work/data"
rm -f "$out/results.txt" "$out/opener.log"
java "$root/samples/desktop/usability/Usability.java" "$cli" "$apk" "$out" 1
# Again, to see the data the first launch kept.
java "$root/samples/desktop/usability/Usability.java" "$cli" "$apk" "$out" 2
