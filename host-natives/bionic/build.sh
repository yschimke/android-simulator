#!/usr/bin/env bash
# Builds the host (glibc, x86_64) stand-ins an APK's own bionic libraries load against:
#
#   host-natives/bionic/build.sh <out>
#
# - libc.so: bionic's own and differing functions, at bionic's symbol version LIBC (libc.c); it
#   links libgcc_s.so.1, whose unwinder serves the `_Unwind_*` imports bionic's libc would (a JVM
#   with its C++ runtime linked in statically, such as Temurin's, does not load it);
# - libdl.so, libm.so: empty; glibc's libc.so.6 and libm.so.6 serve them once BionicLibraries has
#   cleared their version;
# - liblog.so, libandroid.so, libjnigraphics.so: the platform libraries, from the React Native
#   host builds' shims (logging, AAsset, ATrace, AHardwareBuffer, AndroidBitmap);
# - libz.so: glibc's zlib (libz.so.1), under the name Android links it by;
# - libstdc++.so: empty; bionic's is operator new/delete and __cxa_*, which glibc and libc++
#   already give, but libraries (Facebook Conceal, uCrop) still list it;
# - libEGL.so: an EGL with no display (egl.c), for libraries that link EGL for an optional GPU path;
# - libbionicloader.so: not one of Android's; SoLoaderHost's loader (bionicloader.c).
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
shim="$here/../react-native/shim"
mkdir -p "$1"
out="$(cd "$1" && pwd)"
cc="${CC:-clang}" cxx="${CXX:-clang++}"
work="$(mktemp -d)"
trap 'rm -rf "$work"' EXIT

# Everything libc.c exports (its helpers are static) is at version LIBC.
printf 'LIBC {\n  global: *;\n};\n' > "$work/libc.map"
"$cc" -shared -fPIC -O2 -Wall -Wl,-soname,libc.so -Wl,--version-script="$work/libc.map" \
  -o "$out/libc.so" "$here/libc.c" -ldl -Wl,--no-as-needed -lgcc_s

echo "" > "$work/empty.c"
"$cc" -shared -fPIC -Wl,-soname,libdl.so -o "$out/libdl.so" "$work/empty.c" -ldl
"$cc" -shared -fPIC -Wl,-soname,libm.so -o "$out/libm.so" "$work/empty.c" -lm
"$cc" -shared -fPIC -Wl,-soname,libstdc++.so -o "$out/libstdc++.so" "$work/empty.c"
"$cc" -shared -fPIC -O2 -fvisibility=hidden -Wall -Wl,-soname,libEGL.so -o "$out/libEGL.so" "$here/egl.c"
"$cc" -shared -fPIC -Wl,-soname,libz.so -Wl,--no-as-needed -o "$out/libz.so" "$work/empty.c" -l:libz.so.1

inc=(-I"$shim/jni" -I"$shim/include")
for lib in log android; do
  "$cxx" -shared -fPIC -O2 -std=c++17 "${inc[@]}" -Wl,-soname,lib$lib.so \
    -o "$out/lib$lib.so" "$shim/androidshim.cpp"
done
"$cxx" -shared -fPIC -O2 -std=c++17 "${inc[@]}" -Wl,-soname,libjnigraphics.so \
  -o "$out/libjnigraphics.so" "$shim/bitmapshim.cpp"
# SoLoaderHost's RTLD_DEEPBIND loader (bionicloader.c), against the NDK's jni.h like the rest.
"$cc" -shared -fPIC -O2 -I"$shim/jni" -Wl,-soname,libbionicloader.so -o "$out/libbionicloader.so" \
  "$here/bionicloader.c" -ldl
ls "$out"
