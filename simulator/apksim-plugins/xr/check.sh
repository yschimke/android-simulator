#!/usr/bin/env bash
# samples/xr-panels' room, shown and used through the XR plugin, on apksim itself:
#
#   ./gradlew :simulator-apksim-plugin-xr:jar :samples:xr-panels:assembleMinified
#   export ANDROID_SIMULATOR_AGLOSE_APKSIM="$(scripts/aglose-source-build.sh main)"
#   simulator/apksim-plugins/xr/check.sh OUT_DIR
#
# APK and PLUGIN name others than those two builds.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../../.." && pwd)"
apksim="${ANDROID_SIMULATOR_AGLOSE_APKSIM:?the launcher of an apksim build}"
out="$(mkdir -p "$1" && cd "$1" && pwd)"
port="${XR_PORT:-7573}"
apk="${APK:-$root/samples/xr-panels/build/outputs/apk/minified/xr-panels-minified.apk}"
plugin="${PLUGIN:-$here/build/libs/xr.jar}"
# drive CMD...: the commands' answers, a line each. `wait MS` sleeps.
drive() { python3 "$here/../drive.py" "$port" "$@"; }
"$apksim" --headless --fresh --device 1024x640@2 --status-bar off --nav-bar off --control "$port" --plugin "$plugin" "$apk" >"$out/runtime.log" 2>&1 &
pid=$!
trap 'if kill -0 "$pid" 2>/dev/null; then kill "$pid" || true; fi' EXIT
shots=$out
answered=
for _ in $(seq 1 480); do
  if drive ping 2>/dev/null | grep -q pong; then answered=1; break; fi
  sleep 0.25
done
[[ -n "$answered" ]] || { echo "xr-check: the app never answered on the control channel" >&2; exit 1; }

# expect WHAT TEXT CMD...: the commands' answers, which must hold TEXT.
expect() {
  local what=$1 text=$2 got
  shift 2
  got="$(drive "$@" | tee -a "$out/control.log")"
  grep -Fq -- "$text" <<<"$got" || { printf 'xr-check: %s: no "%s" in\n%s\n' "$what" "$text" "$got" >&2; exit 1; }
}
# shown TEXT: waits for it on the screen, and for the screen to be still.
shown() {
  local got
  got="$(drive "wait until text=$1 present 15000" 'settle 10000 300' | tee -a "$out/control.log")"
  grep -q '^wait until .* -> ok ' <<<"$got" || { printf 'xr-check: no "%s" on the screen\n%s\n' "$1" "$got" >&2; drive "xr info" nodes >&2; exit 1; }
}

rm -f "$out/control.log"
expect 'the start' ok 'logcat on'
shown 'planes: FLOOR, TABLE, WALL, WALL, WALL'
expect 'Home Space' 'home space' xr
expect 'no panels there' '"panels":[]' 'xr info'
expect 'the head' 'head: 0.0 0.0 1.5' nodes
expect 'the head moved' 'yaw 10' 'xr head 0.5 0.1 1.2 10 5'
shown 'head: 0.5 0.1 1.2'

# Full Space, asked for by the app: its panels beside its window, each pressed and typed in where it is seen.
expect 'Full Space' tapped 'tap-text Full Space'
shown 'spatial: true'
expect 'the panels' 'panels: Controls, Movable, Turned, main' 'settle 5000 300' xr
expect 'a press' tapped 'tap-text Press'
shown 'pressed 1'
expect 'a field on a panel' ok 'tap-text Type here' 'type hello'
shown hello
expect 'a press from the side' tapped 'xr view 30 10' 'tap-text Press'
shown 'pressed 2'
expect 'the view back' 'view 0 0' 'xr view 0 0' 'settle 5000 300' "shot $shots/panels.png"
# (500,715) is the room; at those pixels of the window is its Home Space button.
expect 'a touch in the room' 'text="spatial: true"' 'tap 500 715' 'settle 5000 300' nodes
expect 'a panel moved' '"position":[0.2,0.5,0.3]' 'xr move Movable 0.2 0.5 0.3' 'settle 5000 300' 'xr info'
expect 'and resized' 'resized' 'xr resize Movable 0.6 0.5'
shown '0.60 x 0.50'
expect 'a panel that does not move' error: 'xr move Turned 0 0 0'
expect 'one panel alone' '"focus":"Turned"' 'xr focus Turned' 'xr info'
expect 'all of them' 'panels: ' 'xr focus none' xr
expect 'an anchor' tapped 'tap-text Anchor'
shown 'anchors: 1'
expect 'half of the room' tapped 'tap-text Half'
shown 'passthrough: 0.5'
expect 'an activity started in Full Space' tapped 'tap-text Straight to panels'
shown Orbiter
expect 'and back from it' ok back
shown 'XR fixture'
expect 'Home Space again' tapped 'tap-text Home Space'
shown 'spatial: false'

# Compose for XR: two panels in a row, one with an orbiter.
expect 'Compose' tapped 'tap-text Compose'
shown 'Compose in Home Space'
expect 'its Full Space' tapped 'tap-text Expand'
shown Orbiter
expect 'a press in Compose' tapped 'tap-text Add to Second'
shown 'Second 1'
expect 'the first is its own' 'text="First 0"' nodes "shot $shots/compose.png"
expect 'back' ok back
shown 'XR fixture'
if grep -q 'the app crashed' "$out/runtime.log"; then echo "xr-check: the app crashed" >&2; exit 1; fi
python3 - "$out/panels.png" <<'PY'
import struct, sys, zlib
def pixel(path, x, y):
  data = open(path, 'rb').read()
  width, height, depth, kind = struct.unpack('>IIBB', data[16:26])
  bytes_per = {2: 3, 6: 4}[kind]
  at, body = 8, b''
  while at < len(data):
    size, name = struct.unpack('>I4s', data[at:at + 8])
    if name == b'IDAT': body += data[at + 8:at + 8 + size]
    at += size + 12
  raw, stride, line = zlib.decompress(body), width * bytes_per, bytearray(width * bytes_per)
  for row in range(y + 1):
    start = row * (stride + 1)
    how, now = raw[start], bytearray(raw[start + 1:start + 1 + stride])
    for i in range(stride):
      left = now[i - bytes_per] if i >= bytes_per else 0
      up, corner = line[i], line[i - bytes_per] if i >= bytes_per else 0
      if how == 1: add = left
      elif how == 2: add = up
      elif how == 3: add = (left + up) // 2
      elif how == 4:
        p = left + up - corner
        add = min((abs(p - left), 0, left), (abs(p - up), 1, up), (abs(p - corner), 2, corner))[2]
      else: add = 0
      now[i] = (now[i] + add) & 255
    line = now
  return tuple(line[x * bytes_per:x * bytes_per + 3])
# The window (white), the panel that has its own place (blue), the turned one (green), and the room between them.
for x, y, want in ((1024, 430, (255, 255, 255)), (260, 560, (220, 235, 255)), (1080, 140, (215, 245, 215)), (500, 640, (0x1c, 0x22, 0x2e))):
  got = pixel(sys.argv[1], x, y)
  if max(abs(a - b) for a, b in zip(got, want)) > 12: sys.exit(f'xr-check: {got} at {x},{y} of {sys.argv[1]}, not {want}')
PY
echo "xr-check: ok ($out/panels.png)"
