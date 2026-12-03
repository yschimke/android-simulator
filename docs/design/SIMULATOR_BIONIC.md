# An APK's own native libraries on a glibc host

**Status:** on by default for React Native APKs on Linux x86_64. LNReader v2.1.4's release APK runs in the simulator on its own x86_64
libraries: React Native 0.86, Hermes, Expo, Nitro, MMKV, op-sqlite and Reanimated, 30
libraries in all. Nothing is rebuilt. It draws its welcome screen and opens the library, which
runs a SQLite query. Its navigation and settings work too. The host-natives React Native
pipeline (`SIMULATOR_REACT_NATIVE.md`) instead compiles every library again for the host, per
app version.

An APK that carries `lib/x86_64/libreactnative.so` takes this route on a Linux x86_64 host. It
uses the stand-ins the distribution ships in `lib-bionic/`. The CLI (`BionicLibraries`) readies
the APK's libraries at launch, and `SoLoaderHost` loads them. `ANDROID_SIMULATOR_BIONIC` changes
that:
- `off` turns the route off;
- a directory of stand-ins (`host-natives/bionic/build.sh <dir>`) is used instead, for any APK
  with x86_64 libraries.

## Why it can work

An x86_64 Android library is an x86_64 ELF shared object. glibc's own dynamic linker loads it
once its imports resolve. In LNReader's 30 libraries:

- Relocations are plain `RELA`, of four types (`RELATIVE`, `64`, `GLOB_DAT`, `JUMP_SLOT`).
  There are no Android packed relocations, no `RELR` and no ELF TLS.
- They import about 330 symbols from bionic, at version `LIBC` (a few at `LIBC_N`). glibc has
  all but 30 of them. The 30 are:
  - platform APIs: `__android_log_*`, `AAsset*`, `ATrace_*`, `AndroidBitmap_*`;
  - bionic's own: `__errno`, `__sF`, `__system_property_get`, `__assert2`,
    `android_set_abort_message`;
  - fortify checks glibc lacks: `__strlen_chk`, `__write_chk` and others.
- The JNI function tables are standard, so `JNIEnv` and `JavaVM` mean the same to the JVM.

## What makes it work

1. **`BionicLibraries.rewrite`** edits each library's `.gnu.version` in place and changes
   nothing else.
   - glibc binds a versioned import (`memcpy@LIBC`) only to a definition of that version.
   - An import the shim does not define has its version cleared, so it binds to glibc's.
   - An import the shim defines is pointed at the `LIBC` need, so it binds to the shim.
   - Every version need on `libc.so`, `libm.so` and `libdl.so` is made weak, so versions the
     shim does not define (`LIBC_N` and others) are not an error.
2. **`build.sh`** builds stand-ins for the libraries Android links against:
   - **`libc.so`** (`libc.c`) defines, at version `LIBC`, what bionic has and glibc lacks. It
     also defines what the two lay out or number differently on x86_64:
     - `sigset_t` is 8 bytes in bionic and 128 in glibc, so `sigemptyset` and friends are
       wrapped.
     - bionic's `struct sigaction` is `{flags, handler, mask, restorer}`.
     - bionic's `jmp_buf` is 88 bytes, too small for glibc's `setjmp` to save the signal mask
       into, so `setjmp` tail-calls `_setjmp`.
     - `sysconf` and `pathconf` names are numbered differently. The tables are generated from
       the NDK's headers (`gen_sysconf.py`).
     - Libraries built for API levels below 23 pass `&__sF[i]` for stdin, stdout and stderr.
       Every stdio function maps these to glibc's streams.
     - `strerror_r` is the POSIX variant in bionic and the GNU variant in glibc.
   - **`liblog.so`, `libandroid.so`, `libjnigraphics.so`** reuse the React Native host builds'
     shims.
   - **`libdl.so`, `libm.so`, `libz.so`** are empty, or forward to glibc's.
   - The rewritten libraries sit beside the stand-ins, in a directory cached by the APK's
     libraries and the stand-ins. The dynamic linker searches no such directory, but takes a
     needed library that is already loaded by its name, so `SoLoaderHost` loads them in
     dependency order. An app's own direct `System.loadLibrary` afterwards (Nitro's, for one)
     finds what it needs loaded.
   - At rewrite time, an import that neither glibc nor the stand-in `libc.so` defines is logged
     with the others like it: a call to one would fail.
3. **`RTLD_DEEPBIND`** (`bionicloader.c`):
   - `libjvm.so` links GNU's libstdc++ and libgcc_s, and the `java` launcher loads it into the
     global scope, which glibc searches first.
   - Without `RTLD_DEEPBIND`, the APK's imports of the C++ runtime (`__cxa_throw`,
     `__gxx_personality_v0`) bind there. The first C++ exception then crashed inside libstdc++'s
     personality routine, which was given an LLVM libunwind context.
   - `SoLoaderHost` loads every library `RTLD_DEEPBIND` before the first load, so each looks in
     its own dependencies (`libc++_shared.so`) first. The stand-ins load plainly.
   - The JVM's own `System.load` afterwards finds the library loaded. It still runs `JNI_OnLoad`
     and finds `Java_` symbols.

## Running it

```sh
android-simulator app.apk
```

The readied libraries are cached under `~/.cache/composeai/host-natives/bionic/`. The route
replaces host builds for that launch. It does nothing on another host, for an APK without
x86_64 libraries, or with `-Djava.library.path` given.

The distribution builds the stand-ins with `-Pandroid-simulator.bionic=true`
(`:simulator-cli:stageBionic`, which runs `build.sh` and needs clang). The release and CI builds
pass it. They are built against the build host's glibc, so a host with an older glibc may not
load them.

## Compared with host builds

|                              | APK's own libraries (this)           | Host builds (`host-natives/react-native`) |
| ---------------------------- | ------------------------------------ | ----------------------------------------- |
| Per app version              | nothing: rewrite at launch (ms)      | a CI build (~30 min), release, index PR   |
| Closed-source native code    | runs                                 | cannot be rebuilt                         |
| Host                         | Linux x86_64 only, x86_64 APK libs   | any host the recipe builds for            |
| Fidelity                     | the shipped code, bionic shimmed     | the same sources, another toolchain       |

Host builds stay the route for macOS and arm64 hosts. On Linux x86_64 this route serves any APK
that ships x86_64 libraries, the day it ships.

## Not done

- **Apps without SoLoader.** The libraries are loaded at the first SoLoader call. An app that
  only calls `System.loadLibrary` would need the simulator to load them at startup instead.
- **Shim coverage.** It is what LNReader's libraries import. What another APK imports and
  neither defines is logged at launch. Behaviour that differs under the same name is not
  caught. Candidates:
  - `pthread` static initializers other than the default (bionic's recursive-mutex
    initializer is not glibc's);
  - `getauxval` details;
  - the `__system_property_*` family beyond `get`;
  - `AHardwareBuffer` from the C side;
  - `dlopen` of a name the rewritten directory lacks.
- **Exit.** The process still aborts at JVM shutdown (fbjni on an unattached thread), as with
  host builds.
- **Eager loading.** Every library in the directory is loaded at the first SoLoader call.
  Loading on demand would need the converter to route `System.loadLibrary` through
  `SoLoaderHost`.
