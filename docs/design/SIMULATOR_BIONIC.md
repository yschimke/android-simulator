# An APK's own native libraries on a glibc host

**Status:** replaced as the default by the
[ELF loader](SIMULATOR_NATIVE_LIBRARIES.md#the-elf-loader) on 2026-12-23. It runs with
`ANDROID_SIMULATOR_ELF_LOADER=off` on Linux x86_64: for every library of a React Native APK, and for
an APK's libraries that no host build serves. LNReader v2.1.4's release APK runs in the simulator on its own x86_64
libraries: React Native 0.86, Hermes, Expo, Nitro, MMKV, op-sqlite and Reanimated, 30
libraries in all. Nothing is rebuilt. It draws its welcome screen and opens the library, which
runs a SQLite query. Its navigation and settings work too. The host-natives React Native
pipeline (`SIMULATOR_REACT_NATIVE.md`) instead compiles every library again for the host, per
app version.

An APK that carries `lib/x86_64/libreactnative.so` takes this route on a Linux x86_64 host. It
uses the stand-ins the distribution ships in `lib-bionic/`. `BionicLibraries` (in
`:simulator-launch`) readies the APK's libraries at launch, for the CLI and for a hosted simulator
(`AppSimulatorLauncher`, which binds the readied directory into the app's jail), and
`SoLoaderHost` loads them. `ANDROID_SIMULATOR_BIONIC` changes
that:
- `off` turns the route off;
- a directory of stand-ins (`host-natives/bionic/build.sh <dir>`) is used instead, for any APK
  with x86_64 libraries, and the loader is then off unless asked for.

The loader still uses this route's stand-ins for the platform's graphics, audio, windows and native
main loop, but not its C library.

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
  - fortify checks glibc lacks: `__strlen_chk`, `__write_chk`, `__strncpy_chk2`,
    `__FD_SET_chk` and others;
  - older NDK code reads `__stack_chk_guard` from libc, not from `%fs:0x28`.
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
     - An app's handler for `SIGSEGV`, `SIGBUS`, `SIGILL` or `SIGFPE` does not replace the
       JVM's, as on Android ART's sigchain keeps the runtime's first. HotSpot faults on purpose
       (safepoint polls, implicit null checks) in its JIT code. Unity's crash handler, put in its
       place, took a safepoint poll on a Java-attached thread for a crash and shut the game down.
       A trampoline sends a fault in anonymous code or the JDK's libraries to the JVM's handler
       and any other to the app's.
     - bionic's `jmp_buf` is 88 bytes, too small for glibc's `setjmp` to save the signal mask
       into, so `setjmp` tail-calls `_setjmp`.
     - `sysconf` and `pathconf` names are numbered differently. The tables are generated from
       the NDK's headers (`gen_sysconf.py`).
     - Libraries built for API levels below 23 pass `&__sF[i]` for stdin, stdout and stderr.
       Every stdio function maps these to glibc's streams.
     - `strerror_r` is the POSIX variant in bionic and the GNU variant in glibc.
     - Imports with their version cleared bind to glibc's *oldest* version of a symbol, not the
       one a glibc program gets. For most symbols the two are the same code. For
       `pthread_cond_*` the oldest is the LinuxThreads-compatible implementation, which rejects
       a condattr with a clock (WebRTC's `CLOCK_MONOTONIC` events aborted Mattermost). For
       `realpath` the oldest rejects a NULL buffer. These, and `pthread_kill`, forward to the
       current version.
     - `__cxa_atexit` registers nothing. glibc would run the libraries' static destructors at
       the JVM's exit, on its VM thread, which is not attached, and fbjni's then aborted the
       process ("Unable to retrieve jni environment"). An app's process is killed on Android,
       not exited. For the same reason `BionicLibraries` empties each library's `.fini_array`,
       which glibc's linker also runs at exit: ZigZag's `libnms.so` lists a function that takes a
       `JavaVM*` there, and the VM thread jumped into its data calling it.
   - Java's monotonic clock (`System.nanoTime()`, `SystemClock.uptimeMillis()`) starts level with
     the host's `CLOCK_MONOTONIC`, which native code reads directly (`MonotonicClock`). On a device
     they are one clock, and engines mix them: Robolectric's starts at 100 ms, and Unity's player,
     comparing a frame time from Java with its own reads, counted every frame as 0.00001 s of
     unscaled time, so Alto's Odyssey's splash fades never finished.
   - Native code's HTTP clients read their proxy from the environment, not the JVM's settings, so
     `--fake-services` has `libbionicloader.so` set `https_proxy` and the rest (`SoLoaderHost`)
     before the APK's libraries load: Unity's libcurl then reaches the canned answers too
     ([SIMULATOR.md](../SIMULATOR.md#canned-answers-for-an-engines-own-services---fake-services)).
   - **`liblog.so`, `libandroid.so`, `libjnigraphics.so`** reuse the React Native host builds'
     shims. `libandroid.so` adds a real `ANativeWindow` over the Java `Surface` it is made from
     (`nativewindow.c`), and the APIs a native main loop uses (`platform.c`): `ALooper` (epoll,
     and the Java main thread's serviced by its `Looper`), `AConfiguration`, and an
     `ASensorManager` and `AChoreographer` with nothing behind them. `libnativewindow.so` needs it.
   - **`libEGL.so`** is Android's EGL over the simulator's host EGL (`HostGl`'s display: Mesa's,
     surfaceless). A window surface is a pbuffer at the window's size, and `eglSwapBuffers` shows
     each frame in the window's `SurfaceView` as Java's OpenGL ES frames are (`egl.c`,
     [`SIMULATOR_OPENGL.md`](SIMULATOR_OPENGL.md)). **`libGLESv2.so`** and **`libGLESv3.so`** need the host's
     `libGLESv2.so.2`. Without a host EGL, or with `ANDROID_SIMULATOR_GL=off`, `libEGL.so` has
     no display, as before. **`libOpenSLES.so`** has no audio device: `slCreateEngine` answers
     unsupported. **`libaaudio.so`** has none either, but its output streams play on time: a
     callback stream's data callback runs on a thread of the stream's own once per burst at the
     stream's rate, and a blocking write takes as long as its frames would play (`aaudio.c`). A
     mixer timed by its output (Wwise's) then keeps time, where with no output at all it would
     not. Together these run a game engine's renderer ([`SIMULATOR_UNITY.md`](SIMULATOR_UNITY.md)).
   - **`libdl.so`, `libm.so`, `libz.so`** are empty, or forward to glibc's. `dlopen` itself is
     the shim's: bionic takes a mode with neither `RTLD_LAZY` nor `RTLD_NOW` (`RTLD_LOCAL`
     alone) and binds now, where glibc refuses it, and Wwise opens `libaaudio.so` that way.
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
   - That `System.load` comes only when the library is asked for by name, never as another
     library's `DT_NEEDED`, as Android's linker loads a dependency without its `JNI_OnLoad`.
     HotSpot's JNI `FindClass` initializes the class it finds (ART's does not), so a
     `JNI_OnLoad` run on another thread can run the `<clinit>` that loads its own library before
     the rest of its natives are registered: `libgesturehandler.so` loading `libworklets.so` let
     React Native's native-modules thread call `AndroidUIScheduler.initHybrid()` unlinked.
   - The exception is a library with no `JNI_OnLoad` that needs one that has it. The JVM's `dlsym`
     finds the dependency's and runs it as the library's own, and `libfbjni.so`'s, run for
     `libhermes.so`, loads "fbjni" from inside itself: it ran twice, one within the other, and
     libc++ aborted (Status). So that dependency is loaded by its own name first.

## Running it

```sh
android-simulator app.apk
```

The readied libraries are cached under `~/.cache/composeai/host-natives/bionic/`. For a React
Native APK, or with a directory in `ANDROID_SIMULATOR_BIONIC`, the route replaces host builds for
that launch.

Any other APK takes it for the libraries no host build serves. The x86_64 libraries left after
`host-natives/index.json` has matched are readied the same way and loaded alongside the host
builds, so an app's own C or C++ loads as its Android build. Freebloks draws its board from Java,
and its texture library `libktx` loads on the route. Antimine's libGDX is a host build, and its
`libsgtatham` takes the route. `ANDROID_SIMULATOR_BIONIC=off` turns this off too.

A hosted simulator (`AppSimulatorLauncher`) takes both uses of the route as the CLI does. Its host
builds come only from its provisioned directory, so the libraries left are those that directory
does not serve, less a Flutter APK's `libflutter.so`. It readies them under the host-natives root
beside its converted-APK cache (`<cache>/host-natives/bionic/`), which a pooled jail already binds.

JNA does not read `java.library.path`, so the route also puts its directory on `jna.library.path`,
joined with any host build's (a `*.library.path` property joins every value). A UniFFI binding
then finds its library there: Element X's `libmatrix_sdk_ffi.so` loads as its Android build when
no host build matches the release, and Element X starts to its onboarding screen.

The route does nothing on another host, for an APK without x86_64 libraries, or with `-Djava.library.path` given.

The distribution builds the stand-ins (`:simulator-cli:stageBionic`, which runs `build.sh` and
needs clang), with the Flutter shim, on a Linux x86_64 host with clang on the PATH, and with
`-Pandroid-simulator.bionic=true` on any host; `=false` leaves them out. The release and CI builds
pass `true`. They are built against the build host's glibc, so a host with an older glibc may not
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
  `__android_log_buf_write`. `libcrashlytics-trampoline.so` is an executable,
  which `dlopen` refuses. Those libraries are not loaded, and the rest are. GL and Skia needed
  `libGLESv3` and EGL, which the stand-ins have had since the native renderer work
  ([`SIMULATOR_UNITY.md`](SIMULATOR_UNITY.md)); Expo Go has not been run against them since.
- Opening a project needs `exp.host` and the project's development server.

## Open-source React Native apps

Five React Native apps from F-Droid, run with their x86_64 libraries. Each has a scenario in `samples/scenarios/react-native/`, which the nightly
[App Integration](../../.github/workflows/app-integration.yml) workflow runs against the pinned
APK, along with LNReader's, on this route and on the
[ELF loader](SIMULATOR_NATIVE_LIBRARIES.md#react-native-on-the-loader). A failing app gets an `app-integration-failure` issue, which closes itself once it passes again.

| App | React Native | Result |
| --- | --- | --- |
| Paperless Mobile 1.4.0 | `libreactnative.so` | Login screen. |
| Mattermost 2.46.2 | `libreactnative.so` | "Connect to your server" screen. It needed `__FD_SET_chk`, the current `pthread_cond_init` (above) and an empty bundle from `RestrictionsManager.getApplicationRestrictions()` (`SimulatorShadowRestrictionsManager`), which Robolectric reports as null. |
| Joplin 3.7.14 | `libreactnative.so` | "Welcome to Joplin!" and its notes. Its OpenSSL loads once `__strncpy_chk2` is defined. It waited forever at "SearchEngine: Updating FTS table": React Native's timers compare `com.facebook.react.common.SystemClock` with the Choreographer's frame time, and only the second ran on Robolectric's clock, so a timer was always in the future. `ShadowReactSystemClock` puts both on the same clock. |
| Standard Notes 3.203.3 | `libreactnative.so` | Its UI, a WebView page. It was black: `Page.startScreencast`, sent while the page was still navigating, failed with "Not attached to an active page", and no frame ever came. `WebViewTab` sends it again once the main frame has navigated or loaded. |
| Status 2.34.4 | `libreactnativejni.so` (Hermes) | "Own your crypto" onboarding, with Create profile and Log in. Four fixes, in the order it met them: `libucrop.so` ends its `.init_array` with a 0, which bionic skips and glibc calls (`BionicLibraries` drops such trailing entries); gomobile's runtime (`libgojni.so`) points file descriptors 1 and 2 at pipes it forwards to `__android_log_write`, which wrote them back to fd 2 and blocked once the pipe filled (the log now goes to a copy of stderr taken at load, and the control channel to `ProcessStreams`, opened before any app library); `WebView.setWebContentsDebuggingEnabled` in `Application.onCreate` needs the WebView factory installed first; and Robolectric's `Trace` throws on a section begun twice, which Android ignores. `libpdfium.cr.so` needs `_ctype_`, now in `libc.c`. Later, status-go's resolver crashed looking up `localhost` on a host whose `/etc/hosts` gives it more than one address (GitHub's runners: 127.0.0.1 and ::1): bionic's `struct addrinfo` has `ai_canonname` before `ai_addr`, glibc's after, so the shim's `getaddrinfo` swaps the two in each entry (and `freeaddrinfo` swaps them back). |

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

- **Shim coverage.** It is what LNReader's libraries import, and what a native renderer's
  (`samples/native-gl`) does. What another APK imports and
  neither defines is logged at launch. Behaviour that differs under the same name is not
  caught. Candidates:
  - `pthread` static initializers other than the default (bionic's recursive-mutex
    initializer is not glibc's);
  - `getauxval` details;
  - the `__system_property_*` family beyond `get` and `find` (which finds none);
  - `AHardwareBuffer` from the C side;
  - `dlopen` of a name the rewritten directory lacks.

- **Eager loading.** Every library in the directory is loaded when the app starts.
  Loading on demand would need the converter to route `System.loadLibrary` through
  `SoLoaderHost`.
