#!/usr/bin/env bash
# The apps of testapps/, each on Google's own client, used by hand through the plugin and then by their tests:
#
#   ./gradlew :simulator-apksim-plugin-play-services:jar :simulator-apksim-plugin-firebase-auth:jar
#   ./gradlew -p simulator/apksim-plugins/play-services/testapps assembleDebug assembleDebugAndroidTest
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   simulator/apksim-plugins/play-services/check.sh OUT_DIR [APP...]
#
# With no APP it is all of them, JOBS (2) at a time. checks/APP.sh is what is done by hand. PLUGIN names another build.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
out="$(mkdir -p "${1:?the folder for logs}" && cd "$1" && pwd)"
shift
apps=("$@")
[[ ${#apps[@]} -gt 0 ]] || for file in "$here"/checks/*.sh; do
  name="$(basename "$file" .sh)"
  [[ "$name" == common ]] || apps+=("$name")
done
failed=0
printf '%s\n' "${apps[@]}" | xargs -P "${JOBS:-2}" -I{} bash "$here/checks/common.sh" {} "$out/{}" || failed=1
[[ $failed == 0 ]] || { echo "play-services-check: failed ($out)" >&2; exit 1; }
echo "play-services-check: ok (${apps[*]})"
