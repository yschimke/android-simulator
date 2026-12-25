test_options=(--location 37.7749,-122.4194 --permissions grant)

# The app asks once as it starts, and counts: no location, the exact one, then what the coarse permission leaves of it.
start --fresh --permissions grant
shown 'FUSED#1 OK null avail=0'
drive 'location 37.7749 -122.4194' 'wait 200' >/dev/null
tap REFRESH 'FUSED#2 OK 37.77490,-122.41940 acc=5.0 avail=0'
drive 'permission revoke android.permission.ACCESS_FINE_LOCATION' 'wait 200' >/dev/null

# coarse ASK LAT LNG: 2 km or so off, on the globe, and not the exact one.
coarse() {
  local got
  drive "location $2 $3" 'wait 200' >/dev/null
  tap REFRESH "FUSED#$1 OK"
  got="$(drive nodes)"
  python3 - "$got" "$@" <<'PY' || fail "a coarse location: $got"
import math, re, sys
got, ask, lat, lng = sys.argv[1], sys.argv[2], float(sys.argv[3]), float(sys.argv[4])
m = re.search(rf'FUSED#{ask} OK ([-0-9.]+),([-0-9.]+) acc=([0-9.]+) avail=0', got)
if not m: sys.exit('not in the answer')
to_lat, to_lng, accuracy = map(float, m.groups())
if not (-90 <= to_lat <= 90 and -180 <= to_lng <= 180): sys.exit('off the globe')
if accuracy < 2000: sys.exit(f'accuracy {accuracy}')
if abs(to_lat - lat) < 1e-5 and abs(to_lng - lng) < 1e-5: sys.exit('the exact location')
a, b = math.radians(lat), math.radians(to_lat)
h = math.sin((b - a) / 2) ** 2 + math.cos(a) * math.cos(b) * math.sin(math.radians(to_lng - lng) / 2) ** 2
away = 2 * 6371000 * math.asin(math.sqrt(h))
if away > 3000: sys.exit(f'{away:.0f} m away')
PY
}
coarse 3 37.7749 -122.4194
coarse 4 80 179.999
coarse 5 80 -179.999
drive 'permission revoke android.permission.ACCESS_COARSE_LOCATION' 'wait 200' >/dev/null
tap REFRESH 'FUSED#6 ERR SecurityException:'
drive 'permission grant android.permission.ACCESS_FINE_LOCATION' 'permission grant android.permission.ACCESS_COARSE_LOCATION' \
  'location none' 'wait 200' >/dev/null
tap REFRESH 'FUSED#7 OK null avail=0'
says 'activity=running confidence=70 from=command' 'gms-location activity running 70' gms-location
stop

# Updates: one listener wants two, the other two go on. One that comes sooner than the second asked for waits for it.
start --fresh --permissions grant
shown 'FUSED#1 OK null avail=0'
updates() { # updates LAT,LNG CMD...
  local at=$1
  shift
  drive "$@" 'wait 1500' >/dev/null
  drive nodes | grep -qE "UPDATES callback=[1-9][0-9]* listener=[1-9][0-9]* two=[12] at $at" || fail "no update at $at after $*: $(drive nodes)"
}
updates '37\.7749,-122\.4194' 'location 37.7749 -122.4194' 'tap-text FOLLOW'
updates '48\.8584,2\.2945' 'location 48.8584 2.2945'
updates '48\.8584,2\.2945' 'permission revoke ACCESS_FINE_LOCATION' 'permission revoke ACCESS_COARSE_LOCATION' 'location 51.5007 -0.1246' 'wait 1200'
updates '40\.6892,-74\.0445' 'permission grant ACCESS_FINE_LOCATION' 'location 40.6892 -74.0445'
updates '40\.6892,-74\.0445' 'tap-text STOP' 'wait 300' 'location 37.7749 -122.4194' 'wait 1200'
stop

# getCurrentLocation() waits for a location, and leaves no request behind. An update's duration ends it.
start --fresh --permissions grant
tap CURRENT 'CURRENT#1 asking'
drive 'location 48.8584 2.2945' >/dev/null
shown 'CURRENT#1 OK 48.8584,2.2945'
tap CURRENT 'CURRENT#2 OK 48.8584,2.2945'
says 'updates=0 ' gms-location
drive 'tap-text BRIEF' 'wait 4500' >/dev/null
brief="$(drive nodes | grep -o 'BRIEF got=[0-9]*')" || fail 'no update within its duration'
says "$brief" 'wait 2500' nodes
