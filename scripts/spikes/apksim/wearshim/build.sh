#!/usr/bin/env bash
# Builds the spike's boot-classpath Data Layer shim for apksim:
#   out/wearshim.jar  our Wearable + spike.wear.* (first on the appended boot classpath)
#   out/gms.jar       Play services wearable/base/basement/tasks from the Gradle cache, minus
#                     the original Wearable.class, dexed (the closure our classes link against)
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-/opt/android-sdk}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
AJ=$SDK/platforms/android-36/android.jar
G=$HOME/.gradle/caches/modules-2/files-2.1/com.google.android.gms
OUT=out; rm -rf "$OUT"; mkdir -p "$OUT"/{aar,c,d1,d2}
JARS=()
for a in play-services-wearable/19.0.0 play-services-base/18.5.0 play-services-basement/18.4.0 play-services-tasks/18.2.0; do
  n=${a%%/*}; f=$(ls "$G/$a"/*/"$n-${a#*/}.aar" | head -1)
  unzip -q -o "$f" classes.jar -d "$OUT/aar/$n"; JARS+=("$OUT/aar/$n/classes.jar")
done
zip -q -d "$OUT/aar/play-services-wearable/classes.jar" 'com/google/android/gms/wearable/Wearable.class'
CP=$(IFS=:; echo "${JARS[*]}")
javac -encoding UTF-8 -nowarn -source 11 -target 11 -cp "$AJ:$CP" -d "$OUT/c" $(find src -name '*.java')
"$BT/d8" --min-api 26 --lib "$AJ" --classpath "${JARS[0]}" --classpath "${JARS[1]}" --classpath "${JARS[2]}" --classpath "${JARS[3]}" --output "$OUT/d1" $(find "$OUT/c" -name '*.class')
"$BT/d8" --min-api 26 --lib "$AJ" --output "$OUT/d2" "${JARS[@]}" 2>&1 | grep -c Warning | sed 's/^/d8 warnings for Play services (missing androidx classes): /' || true
(cd "$OUT/d1" && zip -q ../wearshim.jar classes*.dex)
(cd "$OUT/d2" && zip -q ../gms.jar classes*.dex)
ls -la "$OUT"/*.jar
