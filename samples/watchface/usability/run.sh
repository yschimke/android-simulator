#!/usr/bin/env bash
# Drives samples/watchface as a desk clock (`android-simulator open <apk>`) with real desktop input,
# and prints what happened, how fast, and what it cost: see samples/watchface/README.md. Needs a
# display (or xvfb-run), JDK 21 for the simulator (COMPOSE_PREVIEW_SIMULATOR_JAVA) and the built
# CLI and APK:
#
#   ./gradlew :simulator-cli:installDist :samples:watchface:assembleDebug
#   xvfb-run -a -s "-screen 0 1280x800x24" samples/watchface/usability/run.sh [out-dir]
#
# The face's profile (its window's place, the tap count) goes to a fresh directory.
set -euo pipefail
root="$(cd "$(dirname "$0")/../../.." && pwd)"
out="$(mkdir -p "${1:-$root/build/desk-clock-usability}" && cd "${1:-$root/build/desk-clock-usability}" && pwd)"
cli="$root/simulator/cli/build/install/android-simulator/bin/android-simulator"
apk="$root/samples/watchface/build/outputs/apk/debug/watchface-debug.apk"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT
export XDG_DATA_HOME="$work/data"
rm -f "$out/results.txt"
java "$root/samples/watchface/usability/DeskClockUsability.java" "$cli" "$apk" "$out" 1
# Again: the window comes back where it was left, at the size it was given.
java "$root/samples/watchface/usability/DeskClockUsability.java" "$cli" "$apk" "$out" 2
# No window: stills for a widget.
java "$root/samples/watchface/usability/DeskClockUsability.java" "$cli" "$apk" "$out" 3
