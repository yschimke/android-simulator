#!/usr/bin/env bash
# samples/appfunctions, through the app-functions plugin, on apksim itself:
#
#   ./gradlew :simulator-apksim-plugin-app-functions:jar :samples:appfunctions:assembleDebug
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   simulator/apksim-plugins/app-functions/check.sh OUT_DIR
#
# APK and PLUGIN name others than those two builds.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
apksim="${ANDROID_SIMULATOR_AGLOSE_APKSIM:?the launcher of an apksim build}"
out="$(mkdir -p "$1" && cd "$1" && pwd)"
port="$(python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])')"
drive() { python3 "$here/../drive.py" "$port" "$@"; }

"$apksim" --headless --fresh --control "$port" --plugin "${PLUGIN:-$here/build/libs/app-functions.jar}" \
  "${APK:-$root/samples/appfunctions/build/outputs/apk/debug/appfunctions-debug.apk}" >"$out/runtime.log" 2>&1 &
pid=$!
trap 'if kill -0 "$pid" 2>/dev/null; then kill "$pid" || true; fi' EXIT

fail() {
  echo "app-functions-check: $*" >&2
  tail -20 "$out/runtime.log" >&2
  exit 1
}
shown() {
  local got=
  for _ in $(seq 1 "${2:-60}"); do
    kill -0 "$pid" 2>/dev/null || fail "the app ended"
    got="$(drive nodes 2>/dev/null || true)"
    grep -qF -- "text=\"$1\"" <<<"$got" && return
    sleep 0.25
  done
  fail "no '$1' on the screen: $got"
}
tap() {
  drive "tap-text $1" >/dev/null
  shown "$2"
}

shown ready 480
tap Find 'found [Sum#add, Sum#slow, Times#multiply]'
tap Enabled 'enabled false, then true'
tap Add 'result 42'
tap Multiply 'result 80' # of the app's other service
tap Unknown 'error 1003'
tap 'Other app' 'error 1000' # ERROR_DENIED: it does not hold EXECUTE_APP_FUNCTIONS
tap Cancel 'cancelled in the service'
drive quit >/dev/null 2>&1 || true
wait "$pid" 2>/dev/null || true
echo "app-functions-check: ok"
