#!/bin/bash
# Regenerates the launcher fixtures for DesktopInstallTest, made by aapt2 (unsigned: only their
# manifest and resources are read). Needs ANDROID_HOME with build-tools and a platform.
#
# - adaptive.apk: a launcher activity whose label overrides the application's, a label in two
#   languages, android:appCategory, and an adaptive icon: a colour background and a vector
#   foreground (a circle drawn with arcs, and a gradient bar), with a small legacy PNG beside it.
# - raster.apk: a literal label and only bitmaps, a 48 px mdpi and a 192 px xxxhdpi one.
set -euo pipefail
cd "$(dirname "$0")"
BT=$(ls -d "$ANDROID_HOME"/build-tools/* | sort -V | tail -1)
PLATFORM=$(ls -d "$ANDROID_HOME"/platforms/android-* | sort -V | tail -1)/android.jar
work=$(mktemp -d)
trap 'rm -rf "$work"' EXIT

png() { # png <file> <size> <r> <g> <b>
  python3 - "$@" <<'PY'
import struct, sys, zlib
path, size, r, g, b = sys.argv[1], int(sys.argv[2]), *map(int, sys.argv[3:6])
row = b"\x00" + bytes([r, g, b, 255]) * size
def chunk(t, d):
    c = t + d
    return struct.pack(">I", len(d)) + c + struct.pack(">I", zlib.crc32(c) & 0xffffffff)
data = b"\x89PNG\r\n\x1a\n" + chunk(b"IHDR", struct.pack(">IIBBBBB", size, size, 8, 6, 0, 0, 0))
data += chunk(b"IDAT", zlib.compress(row * size)) + chunk(b"IEND", b"")
open(path, "wb").write(data)
PY
}

a="$work/adaptive"
mkdir -p "$a/res/values" "$a/res/values-de" "$a/res/mipmap-anydpi-v26" "$a/res/mipmap-mdpi" "$a/res/drawable"
cat > "$a/res/values/strings.xml" <<'XML'
<resources>
  <string name="app_name">App Label</string>
  <string name="launcher_name">Launcher &amp; Co</string>
</resources>
XML
cat > "$a/res/values-de/strings.xml" <<'XML'
<resources>
  <string name="launcher_name">Startprogramm</string>
</resources>
XML
cat > "$a/res/values/colors.xml" <<'XML'
<resources>
  <color name="icon_background">#FF3366CC</color>
</resources>
XML
cat > "$a/res/mipmap-anydpi-v26/ic_launcher.xml" <<'XML'
<adaptive-icon xmlns:android="http://schemas.android.com/apk/res/android">
  <background android:drawable="@color/icon_background" />
  <foreground android:drawable="@drawable/ic_launcher_foreground" />
</adaptive-icon>
XML
cat > "$a/res/drawable/ic_launcher_foreground.xml" <<'XML'
<vector xmlns:android="http://schemas.android.com/apk/res/android"
    xmlns:aapt="http://schemas.android.com/aapt"
    android:width="108dp" android:height="108dp"
    android:viewportWidth="108" android:viewportHeight="108">
  <path android:fillColor="#FFFFFFFF" android:pathData="M44,54a10,10 0,1 1,20 0a10,10 0,1 1,-20 0z" />
  <group android:translateY="20">
    <path android:pathData="M36,48h36v4H36z">
      <aapt:attr name="android:fillColor">
        <gradient android:type="linear" android:startX="36" android:startY="0"
            android:endX="72" android:endY="0"
            android:startColor="#FFFF0000" android:endColor="#FF00FF00" />
      </aapt:attr>
    </path>
  </group>
</vector>
XML
png "$a/res/mipmap-mdpi/ic_launcher.png" 48 255 0 0
cat > "$a/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android"
    package="com.example.launcher" android:versionCode="42" android:versionName="2.5.1-beta">
  <application android:label="@string/app_name" android:icon="@mipmap/ic_launcher"
      android:appCategory="productivity">
    <activity android:name=".Settings" android:exported="true" />
    <activity android:name=".Main" android:label="@string/launcher_name" android:exported="true">
      <intent-filter>
        <action android:name="android.intent.action.MAIN" />
        <category android:name="android.intent.category.LAUNCHER" />
      </intent-filter>
    </activity>
  </application>
</manifest>
XML

r="$work/raster"
mkdir -p "$r/res/mipmap-mdpi" "$r/res/mipmap-xxxhdpi"
png "$r/res/mipmap-mdpi/ic_launcher.png" 48 0 255 0
png "$r/res/mipmap-xxxhdpi/ic_launcher.png" 192 0 0 255
cat > "$r/AndroidManifest.xml" <<'XML'
<manifest xmlns:android="http://schemas.android.com/apk/res/android" package="com.example.raster">
  <application android:label="Raster App" android:icon="@mipmap/ic_launcher" />
</manifest>
XML

for name in adaptive raster; do
  "$BT/aapt2" compile --dir "$work/$name/res" -o "$work/$name.zip"
  "$BT/aapt2" link -o "$name.apk" -I "$PLATFORM" --manifest "$work/$name/AndroidManifest.xml" \
    --min-sdk-version 21 --target-sdk-version 36 "$work/$name.zip"
done
