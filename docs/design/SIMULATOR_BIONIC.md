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
  There is no `RELR` and no ELF TLS. Some other APKs' libraries pack them (Android's APS2,
  below).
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
2. **`BionicLibraries.unpackRelocations`** handles Android packed relocations
   (`DT_ANDROID_RELA`, "APS2"), which glibc's linker ignores. A library loaded with them
   unapplied has null pointers wherever a relocation belonged. Expo Go's `libexpo-modules-v2.so`
   then jumped to address 0 from its fini array at exit. The relocations are decoded into a plain
   `RELA` table appended to the file, mapped by a new read-only `PT_LOAD` made from the
   library's `PT_NOTE` header. The two Android tags become `DT_RELA` and `DT_RELASZ`. Of the
   APKs we test against, Expo Go (2 of 43 libraries) and an ARCore app (5 of 7) pack them.
3. **`build.sh`** builds stand-ins for the libraries Android links against:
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
     - `__cxa_atexit` registers nothing. glibc would run the libraries' static destructors at
       the JVM's exit, on its VM thread, which is not attached, and fbjni's then aborted the
       process ("Unable to retrieve jni environment"). An app's process is killed on Android,
       not exited.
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
4. **`RTLD_DEEPBIND`** (`bionicloader.c`):
   - `libjvm.so` links GNU's libstdc++ and libgcc_s, and the `java` launcher loads it into the
     global scope, which glibc searches first.
   - Without `RTLD_DEEPBIND`, the APK's imports of the C++ runtime (`__cxa_throw`,
     `__gxx_personality_v0`) bind there. The first C++ exception then crashed inside libstdc++'s
     personality routine, which was given an LLVM libunwind context.
   - `SoLoaderHost` loads every library `RTLD_DEEPBIND` when the app starts, before its
     `Application` is created (`ApkAppLoader`), so each looks in its own dependencies
     (`libc++_shared.so`) first. The stand-ins load plainly.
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

## Beyond React Native

With `ANDROID_SIMULATOR_BIONIC` set to the stand-ins, an app that is not React Native takes the
route too. Of 37 APKs we test against, 35 ship native code and 34 import nothing the stand-ins
and glibc lack. Run with host builds off:

- Now in Android, JetNews and MeshCore render as with host builds, and the process maps only the
  readied directory's copies.
- MeshCore's DataStore loads `libdatastore_shared_counter.so` through `System.loadLibrary` and
  binds its four `Java_androidx_datastore_core_NativeSharedCounter_*` methods
  (`-Xlog:library=info`). The libraries load at startup, so this works without SoLoader.

## Expo Go

Expo Go 58.0.6 (React Native 0.88) takes the route by default and shows its home screen
("Development servers", Enter URL, Scan QR). It needed three fixes beyond the route:

- **Packed relocations** (above). Without them it crashed at exit.
- **A string constant too long for a class file**, the embedded 73,751-character kernel
  manifest. dex2jar's own fix (`DexFix.fixTooLongStringConstant`) builds the string in
  registers it adds, which it then types wrongly, and `Application.onCreate` failed with a
  `VerifyError`. The converter (`ApkClassConverter.LongStrings`) now builds such a string on
  the operand stack instead.
- **A bind before the session.** Firebase Sessions binds its in-app `SessionLifecycleService`
  from `Application.onCreate`, and the connection was delivered before the session's navigator
  existed, with a null binder. The uncaught exception ended the process. Such a connection now
  waits for the navigator (`Navigator.connectOnceReady`).

What it does not have:

- Its libraries import what neither the stand-ins nor glibc define: Crashlytics'
  `__android_log_buf_write`, `__strncpy_chk2` and `_ctype_`. `libcrashlytics-trampoline.so` is
  an executable, which `dlopen` refuses. GL, Skia and the camera's surface helpers need
  `libGLESv3`, EGL and `ANativeWindow`. Those libraries are not loaded, and the rest are.
- Opening a project needs `exp.host` and the project's development server.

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

- **Shim coverage.** It is what LNReader's libraries import. What another APK imports and
  neither defines is logged at launch. Behaviour that differs under the same name is not
  caught. Candidates:
  - `pthread` static initializers other than the default (bionic's recursive-mutex
    initializer is not glibc's);
  - `getauxval` details;
  - the `__system_property_*` family beyond `get`;
  - `AHardwareBuffer` from the C side;
  - `dlopen` of a name the rewritten directory lacks.

- **Eager loading.** Every library in the directory is loaded when the app starts.
  Loading on demand would need the converter to route `System.loadLibrary` through
  `SoLoaderHost`.
