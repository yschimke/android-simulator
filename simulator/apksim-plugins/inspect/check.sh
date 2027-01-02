#!/usr/bin/env bash
# strictmode, leaks and theme, and the privacy plugin's reads, on samples/inspected, on apksim itself:
#
#   ./gradlew :simulator-apksim-plugin-inspect:jar :simulator-apksim-plugin-privacy:jar :samples:inspected:assembleDebug
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   simulator/apksim-plugins/inspect/check.sh OUT_DIR
#
# APK, PLUGIN and PRIVACY name others than those builds. An empty PRIVACY leaves `reads` out: aglose's own apksim cannot
# run that plugin.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
apksim="${ANDROID_SIMULATOR_AGLOSE_APKSIM:?the launcher of an apksim build}"
out="$(mkdir -p "$1" && cd "$1" && pwd)"
exec python3 "$here/check.py" "$apksim" "${PLUGIN:-$here/build/libs/inspect.jar}" \
  "${APK:-$root/samples/inspected/build/outputs/apk/debug/inspected-debug.apk}" "$out" ${PRIVACY-"$here/../privacy/build/libs/privacy.jar"}
