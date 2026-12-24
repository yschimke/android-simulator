start --fresh
shown loaded
shown 'desc="Tower. Of London."'
tap 'Tower. Of London.' 'idle 51.506,-0.075 z12.0'
says window=Tower 'wait 500' map
drive 'map window Tower' >/dev/null
shown 'window Tower'
tap 'Zoom in' 'idle 51.506,-0.075 z13.0'
says 'camera=51.50550,-0.07540 zoom=13.00' rotate 'wait 1000' map
stop

# Tiles from a server, whose tiles are all one color.
python3 - "$out" <<'PY' &
import http.server, struct, sys, zlib
raw = b"".join(b"\0" + b"\xff\x80\x00" * 8 for _ in range(8))
chunk = lambda kind, data: struct.pack(">I", len(data)) + kind + data + struct.pack(">I", zlib.crc32(kind + data))
png = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", 8, 8, 8, 2, 0, 0, 0)) + chunk(b"IDAT", zlib.compress(raw)) + chunk(b"IEND", b"")
class Tiles(http.server.BaseHTTPRequestHandler):
  def do_GET(self):
    self.send_response(200)
    self.end_headers()
    self.wfile.write(png)
  def log_message(self, *a):
    open(sys.argv[1] + "/asked", "a").write(self.path + "\n")
server = http.server.HTTPServer(("127.0.0.1", 0), Tiles)
open(sys.argv[1] + "/port", "w").write(str(server.server_port))
server.serve_forever()
PY
tiles=$!
trap 'kill "$tiles" 2>/dev/null || true; if [[ -n "$pid" ]] && kill -0 "$pid" 2>/dev/null; then kill "$pid" || true; fi' EXIT
for _ in $(seq 1 40); do [[ -s "$out/port" ]] && break; sleep 0.1; done
start --fresh --jvm "-Dapksim.maps.tiles=http://127.0.0.1:$(cat "$out/port")/{z}/{x}/{y}.png" --jvm "-Dapksim.maps.cache=$out/tiles"
shown loaded
drive 'wait 500' "shot $out/tiles.png" >/dev/null
grep -q '^/12/' "$out/asked" || fail 'no tile was asked for'
