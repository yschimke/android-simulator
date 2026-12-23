#!/usr/bin/env bash
# Rebuilds ElfLibrariesTest's Android libraries (src/test/resources/elf-fixture/<abi>/) with the NDK
# this repository's samples use. They are checked in, so a build or a Mac needs no NDK to test with.
#
#   simulator/host/src/test/elf-fixture/build.sh
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
ndk="${ANDROID_NDK_HOME:-${ANDROID_HOME:?set ANDROID_HOME}/ndk/28.2.13676358}"
bin="$(ls -d "$ndk"/toolchains/llvm/prebuilt/*/bin | head -1)"
for pair in arm64-v8a:aarch64 x86_64:x86_64; do
  out="$here/../resources/elf-fixture/${pair%%:*}"
  mkdir -p "$out"
  lib() {
    local name="$1"
    shift
    "$bin/clang" --target="${pair##*:}-linux-android29" -O2 -fPIC -shared -Wall -Werror \
      -fstack-protector-all -D_FORTIFY_SOURCE=2 -Wl,-z,max-page-size=16384 -Wl,--build-id=none \
      -Wl,--no-as-needed -Wl,-soname,"$name" -L"$out" -o "$out/$name" "$@"
    "$bin/llvm-strip" --strip-unneeded "$out/$name"
  }
  lib libelffixturedep.so "$here/dep.c"
  lib libelffixture.so "$here/fixture.c" -lelffixturedep -llog -lm
  # One that nothing needs, for the fixture to dlopen.
  lib libelfopened.so "$here/dep.c"
  lib libelfonloadfails.so "$here/onloadfails.c"
  lib libelfonloadthrows.so "$here/onloadthrows.c"
  lib libelfcallsback.so "$here/callsback.c"
  lib libelfcalledback.so "$here/calledback.c" -lelfcallsback
  lib libelfcirclea.so "$here/circle.c"
  lib libelfcircleb.so "$here/circle.c" -lelfcirclea
  lib libelfcirclea.so "$here/circle.c" -lelfcircleb
  lib libelfunserved.so "$here/unserved.c" -lGLESv2 -laaudio
  # Without the NDK's own unwinder, so that _Unwind_Resume is left to be Android's.
  lib libelfborrows.so "$here/borrows.c" -nostdlib -lnativewindow -ldl -lc
  # The NDK's C++ runtime by itself, its unwinder hidden, and a library that has neither.
  runtime="$(dirname "$bin")/sysroot/usr/lib/${pair##*:}-linux-android"
  lib libelfcxxabi.so -nostdlib -Wl,--whole-archive "$runtime/libc++abi.a" -Wl,--no-whole-archive \
    "$runtime/libc++_static.a" "$("$bin/clang" --target="${pair##*:}-linux-android29" \
      --print-file-name=libunwind.a)" -Wl,--exclude-libs,libunwind.a \
    "$("$bin/clang" --target="${pair##*:}-linux-android29" -print-libgcc-file-name)" -llog -ldl -lm -lc
  lib libelfcxx.so -fexceptions "$here/cxx.cc" "$here/passes.c" -nostdlib -lelfcxxabi \
    "$("$bin/clang" --target="${pair##*:}-linux-android29" -print-libgcc-file-name)" -lc
  # With the unwinder left to be Android's, all of it, and the compiler's own runtime.
  lib libelflibc.so -fexceptions "$here/libc.c" -nostdlib \
    "$("$bin/clang" --target="${pair##*:}-linux-android29" -print-libgcc-file-name)" -ldl -lc
  lib libelfneedsunserved.so "$here/needsunserved.c" -lelfunserved
done
