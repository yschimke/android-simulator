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
#   host builds' shims (logging, AAsset, ATrace, AHardwareBuffer, AndroidBitmap); libandroid.so
#   adds ANativeWindow over a Java Surface (nativewindow.c) and a native main loop's ALooper,
#   ASensorManager, AChoreographer and AConfiguration (platform.c); libnativewindow.so needs it;
# - libz.so: glibc's zlib (libz.so.1), under the name Android links it by;
# - libstdc++.so: empty; bionic's is operator new/delete and __cxa_*, which glibc and libc++
#   already give, but libraries (Facebook Conceal, uCrop) still list it;
# - libmediandk.so: empty; Unity 6.0's libunity.so (6000.0.85f2) lists it but imports nothing from
#   it, looking its AMedia* functions up at run time, so here it finds none and goes without;
# - libEGL.so: Android's EGL over the simulator's host EGL (HostGl's display, Mesa's), window
#   surfaces drawn into pbuffers whose frames each swap hands to the simulator's Java to show, as
#   Java's OpenGL ES frames are (egl.c); with no host EGL, an EGL with no display;
# - libGLESv2.so, libGLESv3.so: empty; they need the host's libGLESv2.so.2 (Mesa's, through glvnd),
#   which draws in the context egl.c made current;
# - libOpenSLES.so: OpenSL ES with no audio device (opensles.c), so a game's mixer goes on silent;
# - libaaudio.so: AAudio with no audio device whose output streams still play on time (aaudio.c),
#   so a mixer timed by its stream (Wwise's) keeps time;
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
"$cc" -shared -fPIC -Wl,-soname,libmediandk.so -o "$out/libmediandk.so" "$work/empty.c"
"$cc" -shared -fPIC -O2 -fvisibility=hidden -Wall -Wl,-soname,libOpenSLES.so \
  -o "$out/libOpenSLES.so" "$here/opensles.c" -ldl
"$cc" -shared -fPIC -O2 -fvisibility=hidden -Wall -Wl,-soname,libaaudio.so \
  -o "$out/libaaudio.so" "$here/aaudio.c" -lpthread -ldl

# OpenGL ES is the host's: an empty library that needs libGLESv2.so.2 by name, which the dynamic
# linker finds on the host that runs it. Linked against an empty one of that name, so the build
# host needs no OpenGL ES of its own.
"$cc" -shared -fPIC -Wl,-soname,libGLESv2.so.2 -o "$work/libGLESv2.so.2" "$work/empty.c"
for lib in GLESv2 GLESv3; do
  "$cc" -shared -fPIC -Wl,-soname,lib$lib.so -Wl,--no-as-needed -o "$out/lib$lib.so" \
    "$work/empty.c" "$work/libGLESv2.so.2"
done
"$cc" -shared -fPIC -Wl,-soname,libz.so -Wl,--no-as-needed -o "$out/libz.so" "$work/empty.c" -l:libz.so.1

inc=(-I"$shim/jni" -I"$shim/include")
# Both from androidshim.cpp, and neither with its ANativeWindow stubs: a library needing liblog.so
# before libandroid.so would otherwise bind ANativeWindow_fromSurface to a stub that makes none.
"$cxx" -shared -fPIC -O2 -std=c++17 "${inc[@]}" -DANDROID_SIMULATOR_NATIVE_WINDOW \
  -Wl,-soname,liblog.so -o "$out/liblog.so" "$shim/androidshim.cpp" -ldl
"$cc" -c -fPIC -O2 -Wall -fvisibility=hidden -I"$shim/jni" -o "$work/nativewindow.o" \
  "$here/nativewindow.c"
"$cc" -c -fPIC -O2 -Wall -fvisibility=hidden -I"$shim/jni" -o "$work/platform.o" "$here/platform.c"
"$cxx" -shared -fPIC -O2 -std=c++17 "${inc[@]}" -DANDROID_SIMULATOR_NATIVE_WINDOW \
  -Wl,-soname,libandroid.so -o "$out/libandroid.so" "$shim/androidshim.cpp" \
  "$work/nativewindow.o" "$work/platform.o" -lpthread -ldl
"$cc" -shared -fPIC -Wl,-soname,libnativewindow.so -Wl,--no-as-needed \
  -o "$out/libnativewindow.so" "$work/empty.c" "$out/libandroid.so"
# libEGL.so finds HostGl and swaps each frame through libandroid.so (nativewindow.h).
"$cc" -shared -fPIC -O2 -fvisibility=hidden -Wall -I"$shim/jni" -Wl,-soname,libEGL.so \
  -o "$out/libEGL.so" "$here/egl.c" -Wl,--no-as-needed "$out/libandroid.so" -ldl -lpthread
"$cxx" -shared -fPIC -O2 -std=c++17 "${inc[@]}" -Wl,-soname,libjnigraphics.so \
  -o "$out/libjnigraphics.so" "$shim/bitmapshim.cpp"
# SoLoaderHost's RTLD_DEEPBIND loader (bionicloader.c), against the NDK's jni.h like the rest.
"$cc" -shared -fPIC -O2 -I"$shim/jni" -Wl,-soname,libbionicloader.so -o "$out/libbionicloader.so" \
  "$here/bionicloader.c" -ldl -lpthread
ls "$out"
