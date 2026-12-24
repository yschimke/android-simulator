#!/usr/bin/env bash
# samples/ai-glasses' phone screen and its screen on the glasses, through the plugin's `glasses`
# command, on apksim itself; then that screen alone on a device that is the glasses' own:
#
#   ./gradlew :simulator-apksim-plugin-glasses:jar :samples:ai-glasses:assembleMinified
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   simulator/apksim-plugins/glasses/check.sh OUT_DIR
#
# APK and PLUGIN name others than those two builds.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
apksim="${ANDROID_SIMULATOR_AGLOSE_APKSIM:?the launcher of an apksim build}"
out="$(mkdir -p "$1" && cd "$1" && pwd)"
port="${GLASSES_PORT:-7575}"
apk="${APK:-$root/samples/ai-glasses/build/outputs/apk/minified/ai-glasses-minified.apk}"
plugin="${PLUGIN:-$here/build/libs/glasses.jar}"
# drive CMD...: the commands' answers, a line each. `wait MS` sleeps.
drive() { python3 "$here/../drive.py" "$port" "$@"; }
pid=
end() {
  if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then
    kill "$pid" || true
    wait "$pid" 2>/dev/null || true
  fi
}
trap end EXIT

# launch LOG OPTS...: the app with the plugin and OPTS, once it answers.
launch() {
  log="$out/$1"
  shift
  "$apksim" --headless --fresh --control "$port" --plugin "$plugin" "$@" "$apk" >"$log" 2>&1 &
  pid=$!
  for _ in $(seq 1 480); do
    if drive ping 2>/dev/null | grep -q pong; then return; fi
    kill -0 "$pid" 2>/dev/null || fail "apksim ended: $(tail -5 "$log")"
    sleep 0.25
  done
  fail "the app never answered on the control channel"
}
fail() { printf 'glasses-check: %s\n' "$1" >&2; exit 1; }
# expect WHAT TEXT CMD...: the commands' answers, which must hold TEXT.
expect() {
  local what=$1 text=$2 got
  shift 2
  got="$(drive "$@" | tee -a "$out/control.log")"
  grep -Fq -- "$text" <<<"$got" || fail "$what: no \"$text\" in
$got"
}
# shown TEXT [glasses]: waits for it on the phone's screen, or on the glasses'.
shown() {
  local got=
  for _ in $(seq 1 60); do
    got="$(drive "${2:+$2 }nodes" | tee -a "$out/control.log")"
    if grep -Fq -- "$1" <<<"$got"; then return; fi
    sleep 0.25
  done
  fail "no \"$1\" on the ${2:-phone}
$got"
}

rm -f "$out/control.log"
launch phone.log
shown 'glasses connected: true'
shown 'battery: 80%'
expect 'nothing there yet' 'activities: none' glasses
expect 'the battery' ok 'glasses battery 35 charging'
shown 'battery: 35% charging'

# The app's screen on the glasses, at their size, beside the phone's.
expect 'the start' tapped 'tap-text Show on glasses'
shown 'start 1, 450x394, ' glasses
shown 'visuals on, camera 0, no touch' glasses
expect 'its stack' 'activities: ListActivity' glasses
expect 'the phone is still there' PhoneActivity activity
expect 'and is pressed meanwhile' tapped 'tap-text Phone presses: 0'
shown 'Phone presses: 1'
expect 'the camera button' '1 listener' 'glasses camera'
shown 'camera 1' glasses
expect 'the display off' ok 'glasses visuals off'
shown 'visuals off' glasses
expect 'and on' ok 'glasses visuals on'

# The touchpad: a swipe moves the focus down the list, a tap opens the item it is on, there and not on the phone.
expect 'a swipe' ok 'glasses swipe forward' 'wait 1500' "glasses shot $out/list.png"
expect 'a tap' ok 'glasses tap'
shown 'Details of item' glasses
expect 'both screens' 'activities: DetailActivity, ListActivity' glasses
picked="$(drive 'glasses nodes' | grep -o 'Details of item [0-9]*' | grep -o '[0-9]*$')"
shown "picked on the glasses: Item $picked"
shown 'made 1, 450 on display of the glasses' glasses
expect 'made again' ok 'wait 1000' 'glasses key center'
shown 'made 2, 450 on display of the glasses' glasses
expect 'where it was' 'activities: DetailActivity, ListActivity' glasses
expect 'and the phone as it was' 'Phone presses: 1' nodes
expect 'back' ok 'glasses back'
shown 'start 1' glasses
expect 'the list again' 'activities: ListActivity' glasses
expect 'the D-pad' ok 'glasses key down' 'wait 500' 'glasses key center'
shown 'Details of item' glasses

# Gone, and back: their screens end, and the app hears of both.
expect 'gone' ok 'glasses disconnect'
shown 'glasses connected: false'
shown 'ended on the glasses: 1'
expect 'no glasses' error: glasses
expect 'back again' 'ok, display' 'glasses connect'
shown 'glasses connected: true'
expect 'a start after that' tapped 'tap-text Show on glasses'
shown 'start 2, 450x394, ' glasses
expect 'the camera, heard once' 'ok, 1 listener' 'wait 500' 'glasses camera'
expect 'the battery again' ok 'glasses battery 60'
shown 'battery: 60%'
expect 'two swipes at once' ok 'wait 1000' 'glasses swipe forward' 'glasses swipe forward' 'wait 1500' 'glasses tap'
shown 'Details of item' glasses
expect 'a restart' ok restart
shown 'ended on the glasses: 0'
expect 'which ends them' 'activities: none' glasses
end
if grep -q 'the app crashed' "$log"; then fail 'the app crashed'; fi
# The list on black, as the glasses add light only: a corner without any, and the items lit.
python3 - "$here/.." "$out/list.png" <<'PY'
import sys
sys.path.insert(0, sys.argv[1])
from png import read
w, h, at = read(sys.argv[2])
if (w, h) != (450, 394): sys.exit(f'glasses-check: the glasses are {w}x{h}, not 450x394')
if max(at(3, 390)) > 12: sys.exit(f'glasses-check: {at(3, 390)} in the corner, not black')
lit = sum(max(at(x, y)) > 40 for y in range(100, 390, 2) for x in range(0, w, 2))
if lit < 3000: sys.exit(f'glasses-check: the list is not drawn: {lit} lit pixels of {145 * 225} looked at')
PY

launch only.log --plugin-opt glasses.screen=device --device 450x394@1 --status-bar off --nav-bar off \
  --feature android.hardware.touchscreen=false --appearance dark --activity ee.schimke.composeai.samples.aiglasses/.ListActivity
shown 'start 0, 450x394, not projected'
shown 'no touch'
expect 'the only screen' 'this device' glasses
# No `settle`: Glimmer's focused item goes on glowing.
expect 'a tap there' ok 'wait 1500' 'glasses swipe forward' 'wait 1500' 'glasses tap'
shown 'Details of item'
end
if grep -q 'the app crashed' "$log"; then fail "the app crashed on the glasses' own screen"; fi
echo "glasses-check: ok ($out/list.png)"
