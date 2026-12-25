#!/usr/bin/env bash
# common.sh APP OUT_DIR: APP.sh, which uses the app by hand with what is here, and then the app's tests.
set -euo pipefail
app=$1 out=$2
here="$(cd "$(dirname "$0")/.." && pwd)"
apksim="${ANDROID_SIMULATOR_AGLOSE_APKSIM:?the launcher of an apksim build}"
plugin="${PLUGIN:-$here/build/libs/play-services.jar}"
apks="$here/testapps/$app/build/outputs/apk"
apk="$apks/debug/$app-debug.apk"
rm -rf "$out"
mkdir -p "$out"
pid=
launches=0
test_options=()
trap 'if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then kill "$pid" || true; fi' EXIT

fail() { echo "play-services-check: $app: $*" >&2; exit 1; }
free_port() { python3 -c 'import socket; s = socket.socket(); s.bind(("127.0.0.1", 0)); print(s.getsockname()[1])'; }
# drive CMD...: the commands' answers, a line each. `wait MS` sleeps.
drive() { python3 "$here/../drive.py" "$port" "$@" | tee -a "$out/control.log"; }

# start [OPTION...]: the app, whose data outlives a stop; --fresh is without any.
start() {
  port="$(free_port)"
  launches=$((launches + 1))
  "$apksim" --headless --control "$port" --plugin "$plugin" "$@" "$apk" >"$out/runtime-$launches.log" 2>&1 &
  pid=$!
  for _ in $(seq 1 480); do
    if python3 "$here/../drive.py" "$port" ping 2>/dev/null | grep -q pong; then return; fi
    kill -0 "$pid" 2>/dev/null || break
    sleep 0.25
  done
  tail -5 "$out/runtime-$launches.log" >&2
  fail "the app never answered on the control channel"
}
stop() {
  drive quit >/dev/null 2>&1 || true
  wait "$pid" 2>/dev/null || true
  pid=
}
# shown TEXT: waits until the app shows it.
shown() {
  local got
  for _ in $(seq 1 60); do
    got="$(drive nodes)"
    grep -qF -- "$1" <<<"$got" && return
    sleep 0.25
  done
  fail "no '$1' on the screen: $got"
}
# tap TEXT SHOWN: taps the one, then waits for the other.
tap() {
  local got
  for _ in $(seq 1 20); do
    got="$(drive "tap-text $1")"
    grep -q -- '-> tapped' <<<"$got" && break
    sleep 0.25
  done
  grep -q -- '-> tapped' <<<"$got" || fail "$got"
  shown "$2"
}
# says TEXT CMD...: the commands' answers, which must hold TEXT.
says() {
  local text=$1 got
  shift
  got="$(drive "$@")"
  grep -qF -- "$text" <<<"$got" || fail "no '$text' in $got"
}

source "$here/checks/$app.sh"
[[ -z "$pid" ]] || stop
"$apksim" --instrument "$apks/androidTest/debug/$app-debug-androidTest.apk" --plugin "$plugin" ${test_options[@]+"${test_options[@]}"} "$apk" >"$out/tests.log" 2>&1 || true
ran="$(grep -oE '^OK \([0-9]+ tests?\)' "$out/tests.log")" || { sed -n '/^There w/,$p' "$out/tests.log" >&2; fail "its tests (tests.log)"; }
echo "play-services-check: $app: ok, ${ran#OK }"
