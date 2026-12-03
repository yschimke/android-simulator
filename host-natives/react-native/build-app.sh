#!/usr/bin/env bash
# Host (Linux x86_64) builds of everything native in a React Native app's APK, packaged for
# release and host-natives/index.json:
#
#   host-natives/react-native/build-app.sh <app checkout> <apk> <work> <dist>
#
# <app checkout> is the app's sources at the commit <apk> was built from (a release tag); <apk>
# the APK itself, ideally universal, since the build IDs recorded are those of every ABI it
# carries. Steps:
#   1. the app's JS dependencies (its lockfile's package manager), and `expo prebuild` when it
#      keeps no android/ project;
#   2. its x86_64 release build, without its JS bundle, for the prefab packages and per-module CMake configurations the
#      host builds read (its signing does not matter; nothing it produces is kept);
#   3. spike.sh: React Native's own libraries, libappmodules and its codegen libraries;
#   4. modules.py: each native module's own libraries;
#   5. package.py: the archives and react-native-index.json, in <dist>.
#
# Needs what spike.sh needs, plus node with corepack, an Android SDK (ANDROID_HOME) with the NDK
# the app's build asks for, a JDK the app's Gradle accepts at APP_JAVA_HOME (default JAVA_HOME),
# aapt2 (from the SDK's build-tools) and patchelf.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
app="$(cd "$1" && pwd)"
apk="$(cd "$(dirname "$2")" && pwd)/$(basename "$2")"
mkdir -p "$3" "$4"
work="$(cd "$3" && pwd)"
dist="$(cd "$4" && pwd)"
: "${ANDROID_HOME:?an Android SDK at ANDROID_HOME}"

cd "$app"
if [[ -f pnpm-lock.yaml ]]; then
  corepack enable >/dev/null 2>&1 || true
  pnpm install --frozen-lockfile
elif [[ -f yarn.lock ]]; then
  corepack enable >/dev/null 2>&1 || true
  yarn install --immutable 2>/dev/null || yarn install --frozen-lockfile
elif [[ -f bun.lockb || -f bun.lock ]]; then
  bun install --frozen-lockfile
else
  npm ci
fi
if [[ ! -d android ]]; then
  CI=1 npx expo prebuild --platform android --no-install
fi
echo "sdk.dir=$ANDROID_HOME" > android/local.properties

# Without its JS bundle (no-js-bundle.gradle): only the native configuration is read, and an app's
# bundle can need files its own scripts generate first (LNReader's src/generated/build-info).
(cd android && JAVA_HOME="${APP_JAVA_HOME:-$JAVA_HOME}" ./gradlew :app:assembleRelease \
  -PreactNativeArchitectures=x86_64 --console=plain -I "$here/no-js-bundle.gradle")

"$here/spike.sh" "$app" "$work"
python3 "$here/modules.py" "$app" "$work"

aapt2="$(ls "$ANDROID_HOME"/build-tools/*/aapt2 | sort -V | tail -1)"
badging="$("$aapt2" dump badging "$apk" | head -1)"
app_id="$(sed -n "s/.* name='\([^']*\)'.*/\1/p" <<<"$badging")"
app_version="$(sed -n "s/.* versionName='\([^']*\)'.*/\1/p" <<<"$badging")"
app_version_code="$(sed -n "s/.* versionCode='\([^']*\)'.*/\1/p" <<<"$badging")"
rn_version="$(node -p "require('$app/node_modules/react-native/package.json').version")"
python3 "$here/package.py" "$work" --apk "$apk" --react-native "$rn_version" --app "$app_id" \
  --app-version "$app_version" --app-version-code "$app_version_code" --out "$dist"
