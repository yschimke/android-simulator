#!/usr/bin/env bash
# An app that installs watch faces with androidx's Watch Face Push, on apksim itself:
#
#   ./gradlew :simulator-apksim-plugin-watch-face-push:jar :simulator-apksim-plugin-wff-runtime:jar \
#     :samples:facepush:assembleDebug :samples:pushedface:assembleDebug
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   simulator/apksim-plugins/watch-face-push/check.sh OUT_DIR
#
# The faces are drawn by the simulator's own player, which takes them compiled: compiled/ has that.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
apksim="${ANDROID_SIMULATOR_AGLOSE_APKSIM:?the launcher of an apksim build}"
out="$(mkdir -p "$1" && cd "$1" && pwd)"
faces="$root/samples/pushedface/build/outputs/apk"
exec python3 "$here/check.py" "$apksim" "$here/build/libs/watch-face-push.jar" \
  "$here/../wff-runtime/build/libs/wff-runtime.jar" \
  "$root/samples/facepush/build/outputs/apk/debug/facepush-debug.apk" "$faces" "$here/compiled" "$out"
