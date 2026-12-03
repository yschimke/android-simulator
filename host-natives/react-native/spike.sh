#!/usr/bin/env bash
# SPIKE: host (Linux x86_64) builds of a React Native app's native libraries, so its debug APK runs
# in the simulator. Not a host-natives recipe yet (no recipe.properties, nothing in index.json):
# see docs/design/SIMULATOR_REACT_NATIVE.md for what it showed and what a recipe still needs.
#
#   host-natives/react-native/spike.sh <app> <work>
#     -> <work>/lib/: libfbjni, libhermesvm, libjsi, libreactnative, libhermestooling,
#        libappmodules, the app's autolinked libreact_codegen_*, and Fresco's libimagepipeline
#
# <app> is a React Native app (its node_modules installed) whose debug APK has been built once
# for x86_64 (`./gradlew assembleDebug -PreactNativeArchitectures=x86_64` in <app>/android), which
# leaves the prefab packages the app's own CMake build reads. Every version (fbjni, Hermes, folly,
# fmt, glog, double-conversion, fast_float, Fresco) is the one <app>'s react-native pins.
#
# Then, with Metro running in <app> (`npx react-native start`):
#
#   COMPOSE_PREVIEW_SIMULATOR_JVM_OPTIONS="-Djava.library.path=<work>/lib:/usr/lib/llvm-18/lib" \
#     android-simulator <app>/android/app/build/outputs/apk/debug/app-debug.apk --control stdio
#
# Everything is built with clang and libc++, as on Android (c++_shared), since jsi passes C++ types
# between the libraries. Needs (Ubuntu 24.04): clang, libc++-dev, libc++abi-dev, libicu-dev,
# libboost-dev (its 1.83 is React Native's), cmake, ninja, node, git, and a JDK 21 at JAVA_HOME.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
app="$(cd "$1" && pwd)"
mkdir -p "$2"
work="$(cd "$2" && pwd)"
rn="$app/node_modules/react-native"
toml="$rn/gradle/libs.versions.toml"
: "${JAVA_HOME:?a JDK at JAVA_HOME, for <jni.h>}"

pin() { sed -n "s/^$1 *= *\"\(.*\)\"/\1/p" "$toml" | head -1; }
fbjni="$(pin fbjni)" boost="$(pin boost)" dc="$(pin doubleconversion)" ff="$(pin fastFloat)"
fmt="$(pin fmt)" folly="$(pin folly)" glog="$(pin glog)" fresco="$(pin fresco)"
hermes_tag="$(cat "$rn/sdks/.hermesv1version" 2>/dev/null || echo "v$(cat "$rn/sdks/.hermesversion")")"
echo "react-native $(node -p "require('$rn/package.json').version"): fbjni $fbjni, hermes $hermes_tag," \
  "boost $boost, folly $folly, fmt $fmt, glog $glog, fresco $fresco" >&2

host_boost="$(sed -n 's/^#define BOOST_LIB_VERSION "\(.*\)"/\1/p' /usr/include/boost/version.hpp)"
[[ "$boost" == "$host_boost"* ]] || { echo "boost $boost wanted, the host has $host_boost" >&2; exit 1; }

# Sources, as shallow clones at the pinned tags.
src="$work/src"
mkdir -p "$src"
clone() { # <repo> <tag> <dir>
  [[ -d "$src/$3" ]] || git -c advice.detachedHead=false clone -q --depth 1 --branch "$2" \
    "https://github.com/$1.git" "$src/$3"
}
clone facebookincubator/fbjni "v$fbjni" fbjni
clone facebook/hermes "$hermes_tag" hermes
clone google/double-conversion "v$dc" double-conversion
clone facebook/folly "v$folly" folly
clone fastfloat/fast_float "v$ff" fast_float
clone fmtlib/fmt "$fmt" fmt
clone google/glog "v$glog" glog
if [[ ! -d "$src/fresco" ]]; then
  git -c advice.detachedHead=false clone -q --depth 1 --filter=blob:none --sparse \
    --branch "v$fresco" https://github.com/facebook/fresco.git "$src/fresco"
  git -C "$src/fresco" sparse-checkout set imagepipeline-native/src/main/jni
fi

# React Native's own codegen (FBReactNativeSpec), which ReactAndroid's build generates first.
codegen="$work/generated/source/codegen"
if [[ ! -f "$codegen/jni/CMakeLists.txt" ]]; then
  mkdir -p "$codegen"
  node "$app/node_modules/@react-native/codegen/lib/cli/combine/combine-js-to-schema-cli.js" \
    --platform android "$codegen/schema.json" "$rn/src"
  node "$rn/scripts/generate-specs-cli.js" -p android -s "$codegen/schema.json" -o "$codegen" \
    -n FBReactNativeSpec
fi
python3 "$here/prepare-3p.py" "$rn" "$src" "$work/third-party-ndk" "boost=$boost" "glog=$glog"

# clang++ without -Werror: React Native's flags make every host-only warning an error.
mkdir -p "$work/bin"
cat > "$work/bin/clang++" <<'EOF'
#!/bin/bash
args=()
for a in "$@"; do [[ "$a" == -Werror ]] || args+=("$a"); done
exec clang++ "${args[@]}"
EOF
chmod +x "$work/bin/clang++"
export CC=clang CXX="$work/bin/clang++"
libcxx=(-DCMAKE_BUILD_TYPE=Release -DCMAKE_CXX_FLAGS=-stdlib=libc++
  -DCMAKE_SHARED_LINKER_FLAGS=-stdlib=libc++ -DCMAKE_EXE_LINKER_FLAGS=-stdlib=libc++)
build="$work/build"

# The NDK's jni.h (shim/jni), as shim/host.cmake gives everything else: JNIEnv and JavaVM are in
# C++ signatures across these libraries (fbjni's initialize(JavaVM*, ...)), and the JDK's header
# names their structs differently.
# fbjni adds ${JAVA_HOME}/include itself, so its JAVA_HOME is a JDK layout of that header alone.
ndk_jdk="$work/ndk-jni-jdk"
mkdir -p "$ndk_jdk/include/linux"
cp "$here/shim/jni/jni.h" "$ndk_jdk/include/jni.h"
cmake -S "$src/fbjni" -B "$build/fbjni" -G Ninja "${libcxx[@]}" -DFBJNI_SKIP_TESTS=ON \
  -DJAVA_HOME="$ndk_jdk"
ninja -C "$build/fbjni" fbjni
cmake -S "$src/hermes" -B "$build/hermes" -G Ninja "${libcxx[@]}" -DHERMES_ENABLE_DEBUGGER=ON \
  -DHERMES_ENABLE_INTL=OFF -DHERMES_ENABLE_TEST_SUITE=OFF
ninja -C "$build/hermes" hermesvm

# The app's prefab packages (React Native, fbjni, Hermes headers), repointed at the host builds.
prefab="$(find "$app/android/app/.cxx" -path '*/prefab/x86_64/prefab/lib/x86_64-linux-android/cmake' \
  -type d | head -1)"
[[ -n "$prefab" ]] || { echo "no x86_64 prefab packages: build the app's debug APK first" >&2; exit 1; }
hermes_include="$(sed -n 's/.*INTERFACE_INCLUDE_DIRECTORIES "\(.*\)"/\1/p' \
  "$prefab/hermes-engine/hermes-engineConfig.cmake" | head -1)"

cmake -S "$here/rn" -B "$build/rn" -G Ninja "${libcxx[@]}" -DRN_DIR="$rn" -DREACT_BUILD_DIR="$work" \
  -DHERMES_HOST_LIB="$build/hermes/lib/libhermesvm.so" -DHERMES_HOST_INCLUDE="$hermes_include" \
  -DFBJNI_HOST_LIB="$build/fbjni/libfbjni.so" -DFBJNI_HOST_INCLUDE="$src/fbjni/cxx"
ninja -C "$build/rn" reactnative jsi hermestooling

rnlib="$build/rn/rn"
rm -rf "$build/prefab"
cp -r "$prefab" "$build/prefab"
sed -i -E \
  -e "s|\"[^\"]*/libhermestooling.so\"|\"$rnlib/ReactAndroid/src/main/jni/react/hermes/tooling/libhermestooling.so\"|" \
  -e "s|\"[^\"]*/libjsi.so\"|\"$rnlib/ReactCommon/jsi/libjsi.so\"|" \
  -e "s|\"[^\"]*/libreactnative.so\"|\"$rnlib/libreactnative.so\"|" \
  -e "s|\"[^\"]*/libfbjni.so\"|\"$build/fbjni/libfbjni.so\"|" \
  -e "s|\"[^\"]*/libhermesvm.so\"|\"$build/hermes/lib/libhermesvm.so\"|" \
  "$build"/prefab/*/*Config.cmake
cmake -S "$here/app" -B "$build/app" -G Ninja "${libcxx[@]}" -DRN_DIR="$rn" \
  -DAPP_ANDROID_DIR="$app/android" -DAPP_PREFAB="$build/prefab"
ninja -C "$build/app"

# Fresco's libimagepipeline (React Native's image pipeline), with the libjnigraphics shim.
fj="$src/fresco/imagepipeline-native/src/main/jni"
inc=(-I"$here/shim/jni" -I"$here/shim/include" -I"$JAVA_HOME/include" -I"$JAVA_HOME/include/linux"
  -I"$fj/bitmaps" -I"$fj/memchunk" -I"$fj/imagepipeline")
mkdir -p "$build/fresco"
clang -c -fPIC -O2 "${inc[@]}" "$fj/bitmaps/Bitmaps.c" -o "$build/fresco/Bitmaps.o"
clang -c -fPIC -O2 "${inc[@]}" "$fj/memchunk/NativeMemoryChunk.c" -o "$build/fresco/NativeMemoryChunk.o"
clang++ -shared -fPIC -O2 -std=c++17 -stdlib=libc++ -DLOG_TAG='"libimagepipeline"' "${inc[@]}" \
  "$build/fresco/Bitmaps.o" "$build/fresco/NativeMemoryChunk.o" "$fj/imagepipeline/init.cpp" \
  "$fj/imagepipeline/exceptions.cpp" "$here/shim/bitmapshim.cpp" "$here/shim/androidshim.cpp" \
  -o "$build/fresco/libimagepipeline.so"

lib="$work/lib"
rm -rf "$lib"
mkdir -p "$lib"
cp "$build/fbjni/libfbjni.so" "$build/hermes/lib/libhermesvm.so" "$rnlib/libreactnative.so" \
  "$rnlib/ReactCommon/jsi/libjsi.so" \
  "$rnlib/ReactAndroid/src/main/jni/react/hermes/tooling/libhermestooling.so" \
  "$build/fresco/libimagepipeline.so" "$lib/"
find "$build/app" -name '*.so' -exec cp {} "$lib/" \;
echo "$lib"
