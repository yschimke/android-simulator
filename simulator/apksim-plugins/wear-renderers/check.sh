#!/usr/bin/env bash
# The simulator's tile and widget renderers on apksim, with samples/wearsysui:
#
#   ./gradlew :simulator-apksim-plugin-wear-renderers:jar :samples:wearsysui:assembleDebug
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   simulator/apksim-plugins/wear-renderers/check.sh OUT_DIR
#
# APK and PLUGIN name others than those two builds.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
apksim="${ANDROID_SIMULATOR_AGLOSE_APKSIM:?the launcher of an apksim build}"
out="$(mkdir -p "$1" && cd "$1" && pwd)"
exec python3 "$here/check.py" "$apksim" "${PLUGIN:-$here/build/libs/wear-renderers.jar}" \
  "${APK:-$root/samples/wearsysui/build/outputs/apk/debug/wearsysui-debug.apk}" "$out"
