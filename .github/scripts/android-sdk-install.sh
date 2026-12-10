#!/usr/bin/env bash
# Installs the Android SDK packages a job needs that the runner's SDK lacks, retrying a failed
# download, and exports ANDROID_HOME. Usage: android-sdk-install.sh [--ndk] <sdk package>...
#
# --ndk adds the NDK samples/native-gl pins. Otherwise the Android Gradle plugin downloads it while
# configuring that project, in every job that runs Gradle, and a corrupt download ("Error reading
# Zip content from a SeekableByteChannel") fails the build with no retry.
set -euo pipefail
SDK="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-/usr/local/lib/android/sdk}}"
SDKMANAGER="$SDK/cmdline-tools/latest/bin/sdkmanager"
here="$(cd "$(dirname "$0")/../.." && pwd)"

packages=()
for arg in "$@"; do
  if [ "$arg" = "--ndk" ]; then
    version="$(sed -n 's/^ *ndkVersion = "\([^"]*\)".*/\1/p' "$here/samples/native-gl/build.gradle.kts")"
    [ -n "$version" ] || { echo "::error::no ndkVersion in samples/native-gl/build.gradle.kts"; exit 1; }
    packages+=("ndk;$version")
  else
    packages+=("$arg")
  fi
done

# Whether [package] is already in the SDK.
installed() {
  case "$1" in
    "platforms;"*) [ -f "$SDK/platforms/${1#platforms;}/android.jar" ] ;;
    *) [ -f "$SDK/${1//;//}/source.properties" ] || [ -f "$SDK/${1//;//}/package.xml" ] ;;
  esac
}

for package in "${packages[@]}"; do
  if installed "$package"; then
    echo "$package: already installed"
    continue
  fi
  for attempt in 1 2 3; do
    # Not `yes | sdkmanager`: under pipefail, yes dying of SIGPIPE fails the pipeline.
    if "$SDKMANAGER" "$package" >/dev/null < <(yes) && installed "$package"; then
      echo "$package: installed"
      break
    fi
    if [ "$attempt" = 3 ]; then
      echo "::error::sdkmanager could not install $package"
      exit 1
    fi
    echo "::warning::sdkmanager could not install $package (attempt $attempt of 3)"
    rm -rf "$SDK/.temp"
    sleep $((attempt * ${SDK_RETRY_SECONDS:-15}))
  done
done

if [ -n "${GITHUB_ENV:-}" ]; then echo "ANDROID_HOME=$SDK" >> "$GITHUB_ENV"; fi
