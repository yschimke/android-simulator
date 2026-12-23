#!/usr/bin/env bash
# Builds the ELF loader (docs/design/SIMULATOR_NATIVE_LIBRARIES.md), which runs an APK's own Android
# libraries in the simulator's JVM, for the machine it runs on:
#
#   host-natives/elfloader/build.sh <out>
#
# - macOS arm64: libelfloader.dylib, for an APK's arm64-v8a libraries. Needs Xcode's command line
#   tools.
# - Linux x86_64: libelfloader.so, for its x86_64 ones. Needs gcc (bionic_libc.c uses _Float128,
#   which clang does not have for x86_64).
#
# The JNI and JVMTI headers come from JAVA_HOME. upstream/ is apksim's, unmodified (README.md);
# simulator.c, dlopen.c, onload.c, resolve.c, linux.c and signals.c are ours. The file lists and flags are those of
# apksim's scripts/build-native.sh, less the files README.md names as left out.
set -euo pipefail
here="$(cd "$(dirname "$0")" && pwd)"
mkdir -p "$1"
out="$(cd "$1" && pwd)"
up="$here/upstream"
os="${ELFLOADER_OS:-$(uname -s)}" arch="${ELFLOADER_ARCH:-$(uname -m)}"
java_home="${JAVA_HOME:-}"
if [[ -z "$java_home" && "$(uname -s)" == Darwin ]]; then java_home="$(/usr/libexec/java_home)"; fi
[[ -f "$java_home/include/jvmti.h" ]] || {
  echo "elfloader: JAVA_HOME ($java_home) has no include/jvmti.h; set it to a JDK" >&2
  exit 1
}

# elfloader.c is built through resolve.c, bionic_common.c through dlopen.c, and jnibridge.c or
# linux/jnibridge_linux.c through onload.c. On Linux bionic_signals.c is, through signals.c.
common=(sharedmem.c bionic_libc.c bionic_wchar.c jnigraphics.c assets.c alooper.c
  atrace.c crashnotes.c rawsyscalls.c)
case "$os-$arch" in
  Darwin-arm64)
    mac=(bionic_signals.c bionic.c bionic_sys.c bionic_net.c bionic_events.c bionic_inotify.c)
    # xlocale.h: an older SDK's locale.h does not declare locale_t, which elfloader.h uses.
    # shellcheck disable=SC2086 # CC may carry arguments (zig cc -target ...)
    ${CC:-clang} -O2 -dynamiclib -Wno-deprecated-declarations -include xlocale.h \
      -I"$java_home/include" -I"${JNI_MD_DIR:-$java_home/include/darwin}" \
      -install_name @rpath/libelfloader.dylib -o "$out/libelfloader.dylib" \
      "${common[@]/#/$up/}" "${mac[@]/#/$up/}" "$here/simulator.c" "$here/dlopen.c" "$here/onload.c" "$here/resolve.c"
    ;;
  Linux-x86_64)
    linux=(linux/bionic_linux.c)
    # shellcheck disable=SC2086
    ${CC:-gcc} -O2 -shared -fPIC -D_GNU_SOURCE -include "$here/compat.h" -I"$java_home/include" -I"$java_home/include/linux" \
      -Wl,-soname,libelfloader.so -o "$out/libelfloader.so" \
      "${common[@]/#/$up/}" "${linux[@]/#/$up/}" "$here/linux.c" "$here/signals.c" "$here/simulator.c" "$here/dlopen.c" "$here/onload.c" "$here/resolve.c" -ldl -lm -lpthread
    ;;
  *)
    echo "elfloader: no build for $os $arch (macOS arm64 and Linux x86_64 only)" >&2
    exit 1
    ;;
esac
