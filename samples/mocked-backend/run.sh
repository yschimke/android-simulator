#!/usr/bin/env bash
# Records an app against a mocked backend: MockServer for its HTTP, the poll server for its live
# card, and a local simulator-service, whose recorder writes the .rcrec. See README.md.
#
#   samples/mocked-backend/run.sh <heron-debug.apk> [out.rcrec] [catalog-dir]
set -euo pipefail

here="$(cd "$(dirname "$0")" && pwd)"
root="$(cd "$here/../.." && pwd)"
apk="$(realpath "$1")"
out="$(realpath -m "${2:-$here/build/heron.rcrec}")"
catalog="${3:-}"
build="$here/build"
mkdir -p "$build"

mockserver_version=5.15.0
jar="$build/mockserver-netty-no-dependencies-$mockserver_version.jar"
if [[ ! -f "$jar" ]]; then
  curl -fsSLo "$jar" "https://repo1.maven.org/maven2/org/mock-server/mockserver-netty-no-dependencies/$mockserver_version/mockserver-netty-no-dependencies-$mockserver_version.jar"
fi
# The CA MockServer signs the HTTPS answers it makes up with: the app is told to trust it.
unzip -p "$jar" org/mockserver/socket/CertificateAuthorityCertificate.pem > "$build/mockserver-ca.pem"

# GRADLE_ARGS: anything more Gradle needs here, e.g. -PrcPlayerWasmDist=<zip> offline.
(cd "$root" && ./gradlew -q ${GRADLE_ARGS:-} :simulator-cli:installDist :simulator-service:installDist \
  :samples:mocked-backend:poll-server:installDist)
simulator="$root/simulator/cli/build/install/android-simulator"
# Host builds of the APK's native libraries (Heron's SQLite).
"$simulator/bin/android-simulator" host-natives --dir "$build/natives" --platform linux-x86_64 --apk "$apk"

pids=()
cleanup() { kill "${pids[@]}" 2>/dev/null || true; wait 2>/dev/null || true; }
trap cleanup EXIT

java -jar "$jar" -serverPort 1080 -logLevel WARN > "$build/mockserver.log" 2>&1 &
pids+=($!)
"$here/poll-server/build/install/poll-server/bin/poll-server" 8090 > "$build/poll-server.log" 2>&1 &
pids+=($!)
export SIM_ADMIN_TOKEN="mocked-backend-sample-operator-token"
SIM_HOST=127.0.0.1 SIM_PORT=8766 SIM_STATE_DIR="$build/service" \
  SIM_SANDBOX=none SIM_ALLOW_UNSANDBOXED=1 \
  SIM_SIMULATOR_HOME="$simulator" SIM_HOST_NATIVES_DIR="$build/natives" \
  "$root/simulator/service/build/install/simulator-service/bin/simulator-service" \
  > "$build/service.log" 2>&1 &
pids+=($!)

for url in http://127.0.0.1:1080/mockserver/status http://127.0.0.1:8090/control/polls/none \
  http://127.0.0.1:8766/; do
  for _ in $(seq 1 120); do
    code="$(curl -s -o /dev/null -w '%{http_code}' -X "$([[ $url == *mockserver* ]] && echo PUT || echo GET)" "$url" || true)"
    [[ "$code" != "000" ]] && break
    sleep 1
  done
done

node "$here/record.mjs" --apk "$apk" --out "$out" --mockserver-ca "$build/mockserver-ca.pem" \
  ${catalog:+--catalog "$catalog"}
echo "Recorded $out"
