#!/usr/bin/env bash
# strictmode, leaks and ui theme on samples/inspected, through the inspect plugin, on apksim itself:
#
#   ./gradlew :simulator-apksim-plugin-inspect:jar :samples:inspected:assembleDebug
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   simulator/apksim-plugins/inspect/check.sh OUT_DIR
#
# APK and PLUGIN name others than those two builds.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
apksim="${ANDROID_SIMULATOR_AGLOSE_APKSIM:?the launcher of an apksim build}"
out="$(mkdir -p "$1" && cd "$1" && pwd)"
exec python3 "$here/check.py" "$apksim" "${PLUGIN:-$here/build/libs/inspect.jar}" \
  "${APK:-$root/samples/inspected/build/outputs/apk/debug/inspected-debug.apk}" "$out"
