#!/usr/bin/env bash
# Builds the spike's probe APKs with the SDK's own tools (no Gradle):
#   out/probe.apk          spike.probe, no INTERNET, classes.dex only
#   out/probe-net.apk      spike.probe with INTERNET
#   out/probe-inj.apk      probe.apk + classes2.dex (spike.inject.Agent), zipaligned and re-signed
#   out/probe-net-inj.apk  probe-net.apk + classes2.dex
#   out/peer.apk           spike.peer: an exported activity, service, provider and receiver
#   out/agent.jar          the agent as a dex jar, for the engine's classpath route
set -euo pipefail
cd "$(dirname "$0")"
SDK=${ANDROID_HOME:-/opt/android-sdk}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
AJ=$(ls "$SDK"/platforms/android-36/android.jar)
OUT=out; mkdir -p "$OUT"; find "$OUT" -mindepth 1 ! -name debug.keystore -delete; mkdir -p "$OUT"/{c,d1,d2,dp,cp}
KS="$OUT/debug.keystore"
[ -f "$KS" ] || keytool -genkeypair -keystore "$KS" -storepass android -keypass android -alias spike \
  -keyalg RSA -keysize 2048 -validity 3650 -dname "CN=spike" >/dev/null 2>&1
sign() { "$BT/zipalign" -f -p 4 "$1" "$1.al"; "$BT/apksigner" sign --ks "$KS" --ks-pass pass:android --out "$2" "$1.al"; rm -f "$1.al" "$2.idsig"; }

javac -encoding UTF-8 -nowarn -source 11 -target 11 -cp "$AJ" -d "$OUT/c" src/spike/probe/*.java 2>&1 | grep -E "error|Error" && exit 1 || true
javac -encoding UTF-8 -nowarn -source 11 -target 11 -cp "$AJ" -d "$OUT/c" inject/spike/inject/*.java 2>&1 | grep -E "error|Error" && exit 1 || true
javac -encoding UTF-8 -nowarn -source 11 -target 11 -cp "$AJ" -d "$OUT/cp" peer/spike/peer/*.java 2>&1 | grep -E "error|Error" && exit 1 || true
"$BT/d8" --min-api 26 --lib "$AJ" --output "$OUT/d1" "$OUT"/c/spike/probe/*.class
"$BT/d8" --min-api 26 --lib "$AJ" --output "$OUT/d2" "$OUT"/c/spike/inject/*.class
"$BT/d8" --min-api 26 --lib "$AJ" --output "$OUT/dp" "$OUT"/cp/spike/peer/*.class
(cd "$OUT/d2" && zip -q ../agent.jar classes.dex)

for v in probe probe-net; do
  m="$OUT/$v.xml"; sed 's/<!--INTERNET-->/'"$([ $v = probe-net ] && echo '<uses-permission android:name="android.permission.INTERNET" \/>')"'/' AndroidManifest.xml > "$m"
  "$BT/aapt2" link -o "$OUT/$v.u.apk" -I "$AJ" --manifest "$m"
  (cd "$OUT/d1" && zip -q ../$v.u.apk classes.dex)
  sign "$OUT/$v.u.apk" "$OUT/$v.apk"
  # The injection route: add the agent as classes2.dex to the built, signed APK, then re-sign.
  cp "$OUT/$v.apk" "$OUT/$v-inj.u.apk"
  cp "$OUT/d2/classes.dex" "$OUT/classes2.dex"; (cd "$OUT" && zip -q $v-inj.u.apk classes2.dex)
  sign "$OUT/$v-inj.u.apk" "$OUT/$v-inj.apk"
done
"$BT/aapt2" link -o "$OUT/peer.u.apk" -I "$AJ" --manifest peer/AndroidManifest.xml
(cd "$OUT/dp" && zip -q ../peer.u.apk classes.dex)
sign "$OUT/peer.u.apk" "$OUT/peer.apk"
rm -f "$OUT"/*.u.apk "$OUT"/*.xml "$OUT/classes2.dex"
ls -1 "$OUT"/*.apk "$OUT"/*.jar
