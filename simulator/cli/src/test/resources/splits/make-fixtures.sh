#!/bin/bash
# Regenerates the split-APK fixtures: a base and a density and a language split, made by aapt2
# from res/ below, signed with the debug key. Needs ANDROID_HOME with build-tools and a platform.
set -euo pipefail
cd "$(dirname "$0")"
BT=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
PLATFORM=$(ls -d "$ANDROID_HOME"/platforms/android-* | sort -V | tail -1)/android.jar
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT
mkdir -p "$work/res/values" "$work/res/values-de" "$work/res/drawable-mdpi" "$work/res/drawable-xxhdpi"
cat > "$work/res/values/strings.xml" <<'XML'
<resources>
  <string name="app_name">Splits</string>
  <string name="styled">Hello <b>bold</b> world</string>
  <string name="only_default">Only in the base</string>
  <plurals name="items"><item quantity="one">%d item</item><item quantity="other">%d items</item></plurals>
</resources>
XML
cat > "$work/res/values-de/strings.xml" <<'XML'
<resources>
  <string name="app_name">Teilungen</string>
  <string name="styled">Hallo <i>kursiv</i> Welt</string>
  <plurals name="items"><item quantity="one">%d Ding</item><item quantity="other">%d Dinge</item></plurals>
</resources>
XML
# 1x1 PNGs: a different byte per density.
printf '\x89PNG\r\n\x1a\n\x00\x00\x00\rIHDR\x00\x00\x00\x01\x00\x00\x00\x01\x08\x00\x00\x00\x00:~\x9bU\x00\x00\x00\nIDATx\x9cc`\x00\x00\x00\x02\x00\x01H\xaf\xa4q\x00\x00\x00\x00IEND\xaeB`\x82' > "$work/res/drawable-mdpi/dot.png"
cp "$work/res/drawable-mdpi/dot.png" "$work/res/drawable-xxhdpi/dot.png"
cat > "$work/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.splits">
  <application android:label="@string/app_name" />
</manifest>
XML
"$BT/aapt2" compile --dir "$work/res" -o "$work/compiled.zip"
"$BT/aapt2" link -o "$work/base.apk" -I "$PLATFORM" --manifest "$work/AndroidManifest.xml" \
  --no-auto-version --no-compress \
  --split "$work/xxhdpi.apk:xxhdpi" --split "$work/de.apk:de" "$work/compiled.zip"
for apk in base xxhdpi de; do
  "$BT/apksigner" sign --ks "$HOME/.android/debug.keystore" --ks-pass pass:android \
    --key-pass pass:android --ks-key-alias androiddebugkey --out "$apk.apk" "$work/$apk.apk"
  rm -f "$apk.apk.idsig"
done
