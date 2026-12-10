# React Native apps in the simulator (spike)

**Status: spike, 2026-12-03.** A React Native 0.88.1 debug APK (the `@react-native-community/cli`
template, New Architecture, Hermes) runs in the simulator on Linux x86_64:
- Hermes runs the app's JavaScript on the host.
- Fabric mounts ordinary Android Views, which Robolectric draws.
- `tap`, `hierarchy` and `screenshot` work on it.

Nothing here is wired into a release yet:
- The host libraries come from [`host-natives/react-native/spike.sh`](../../host-natives/react-native/spike.sh), not from `index.json`.
- `--jvm-opt` (or `COMPOSE_PREVIEW_SIMULATOR_JVM_OPTIONS`) puts them on the simulator's path.

The simulator-side change it needed, `ShadowSoLoader`, is in.

| The template's welcome screen | A `Pressable` after three `tap`s |
| --- | --- |
| ![The React Native template's welcome screen in the simulator](evidence/simulator-react-native/template-welcome.png) | ![A counter button reading "Taps: 3"](evidence/simulator-react-native/counter-tapped.png) |

[`SIMULATOR_NATIVE_LIBRARIES.md`](SIMULATOR_NATIVE_LIBRARIES.md#out-of-scope-frameworks-that-are-the-app)
put React Native out of scope as "a framework that is the app". That is true of Flutter and Unity,
which draw their own pixels (Flutter has since taken another route:
[`SIMULATOR_FLUTTER.md`](SIMULATOR_FLUTTER.md)). It is not true of React Native. Its C++ core (Fabric) computes layout
and then mounts real `android.view.View`s through Java:
- `ReactViewGroup`
- `ReactTextView`, which measures text with `StaticLayout`
- `ReactImageView`

The simulator already runs all of that. So React Native is a native-libraries problem: strategy C,
building from source for the host, as for graphics-path, Rive and Filament.

## What runs

```
android-simulator app-debug.apk --control stdio --jvm-opt -Djava.library.path=<work>/lib:/usr/lib/llvm-18/lib
```

The run, with Metro (`npx react-native start`) serving the bundle on `localhost:8081`:

1. `MainApplication.onCreate` calls `loadReactNative`. SoLoader then loads every library the app asks
   for from the host builds, through `ShadowSoLoader`.
2. `MainActivity` starts the bridgeless `ReactHost`. It finds Metro and fetches the bundle over the
   simulator's network. Hermes evaluates it:
   `I/ReactNativeJS: Running "RnSpike" with {"rootTag":1,"initialProps":{},"fabric":true}`.
3. Fabric commits and the views mount. `hierarchy` lists them; for example a `TextView` with the
   text `JS Engine: Hermes (1.0.0)`.
4. Fresco fetches the logo from Metro and decodes it. This goes through the host build of its
   `libimagepipeline`.
5. `tap` on a `Pressable` runs the JS handler, and `useState` re-renders. This was checked three
   times in a row.

The libraries, built for Linux x86_64 with clang 18 and libc++:

| Library | From | Size |
| --- | --- | --- |
| `libfbjni.so` | fbjni 0.7.0 (its own host build) | 0.2 MB |
| `libhermesvm.so` | Hermes `hermes-v260318099.0.5`, the tag React Native pins | 6.1 MB |
| `libjsi.so`, `libreactnative.so`, `libhermestooling.so` | `ReactAndroid/src/main/jni` and `ReactCommon` of the app's `node_modules/react-native` | 1.0, 11.6, 0.2 MB |
| `libappmodules.so`, `libreact_codegen_safeareacontext.so` | **the app's own** C++: `default-app-setup`, its autolinking and its libraries' codegen | 0.2, 0.2 MB |
| `libimagepipeline.so` | Fresco 3.7.0's `imagepipeline-native` | 28 KB |

A clean build takes about 20 minutes on 4 cores. React Native's own libraries take about 10 of
those and Hermes about 6. Rebuilding only the app's libraries takes seconds.

## What it took

**SoLoader.**
- Under Robolectric, SoLoader thinks it is on Android. It opens the APK, reads each bionic
  library's ELF dependencies, and fails on `libdl.so` before the JVM is ever asked.
- The `com.facebook.soloader.enabled=false` manifest switch does not help. React Native passes an
  `ExternalSoMapping` (its merged-library map), and SoLoader's `initEnableConfig` then returns
  `true` regardless of the switch.
- [`ShadowSoLoader`](../../simulator/core/src/main/java/ee/schimke/composeai/simulator/shadows/ShadowSoLoader.java)
  replaces `loadLibrary`:
  - It maps the name through the app's `ExternalSoMapping`, so `react_featureflagsjni` becomes
    `reactnative`.
  - It calls `System.loadLibrary` on the mapped name.
  - It then calls the mapping's `invokeJniOnload`, which runs the merged library's per-name
    `JNI_OnLoad_*`, as SoLoader does on a device.
- A missing library is now a plain `UnsatisfiedLinkError` naming it, the same contract as every
  other host-natives library.

**libc++, not libstdc++.**
- jsi passes C++ types (`std::string`, `std::shared_ptr`, `std::function`) between `libhermesvm`,
  `libjsi`, `libreactnative` and `libappmodules`, so all of them need the same standard library.
- React Native's C++ assumes libc++. With libstdc++ it fails on `std::format` and on missing
  transitive `<cstdint>` includes.
- Everything is built with `-stdlib=libc++` (Ubuntu's `libc++-dev`). This mirrors Android's
  `c++_shared`. The simulator needs `libc++.so.1` on the library path (`/usr/lib/llvm-18/lib`).

**What the NDK toolchain gave the build for free** ([`shim/host.cmake`](../../host-natives/react-native/shim/host.cmake)):
- **`ANDROID` macro and CMake variable.** These select the `platform/android` sources, whose JNI
  interop is the whole point. `RN_SERIALIZABLE_STATE` is also defined, because React Native sets
  it only `if(ANDROID)`. `__ANDROID__` is *not* defined: it only switches logging paths and some
  bionic assumptions.
- **`liblog`.** `__android_log_print` writes to stderr in logcat's format.
- **`libandroid`'s asset manager.** `AAssetManager_fromJava` keeps the Java `AssetManager`, and
  `AAssetManager_open` reads through it over JNI. This serves a bundled `index.android.bundle`.
- **`libjnigraphics`** (Fresco's `Bitmaps.c`). `AndroidBitmap_lockPixels` copies the Java
  `Bitmap`'s pixels out with `copyPixelsToBuffer`, and unlock copies them back.
- **bionic's `<sys/endian.h>`, and its `dirname(const char*)`.** One file uses each.
- **libatomic.** The NDK links it implicitly. Without it, the first `std::atomic` of a large type
  is an unresolved `__atomic_load` at run time, after the libraries have loaded.

**React Native's build inputs:**
- **`third-party-ndk/`.** folly, fmt, glog, double-conversion and fast_float are cloned at the
  tags `gradle/libs.versions.toml` pins, and laid out as ReactAndroid's Gradle tasks lay them out
  ([`prepare-3p.py`](../../host-natives/react-native/prepare-3p.py)). Boost comes from the host's
  headers: Ubuntu 24.04's 1.83 is React Native's.
- **React Native's own codegen (`FBReactNativeSpec`).** It is generated with the codegen CLI from
  the package's `src/`.
- **Hermes headers.** These come from the app's prefab package, so they are the exact
  `hermes-android` the APK was built with.
- **`-Werror`.** React Native's flags make every host-only warning an error. A `clang++` wrapper
  drops the flag.

**A simulator bug.** `--jvm-opt` was accepted and then dropped. It now reaches the simulator JVM,
as `COMPOSE_PREVIEW_SIMULATOR_JVM_OPTIONS` did.

## A released app: LNReader

[LNReader](https://github.com/lnreader/lnreader) v2.1.4 runs from its own GitHub release APK
(`LNReader-v2.1.4-x86_64.apk`) and draws its first-run screen: the welcome page and theme
picker. It is a release build of React Native 0.86 and Expo 57. Its Hermes bytecode (version 98)
runs on the host build of the pinned Hermes v1 tag. Its native modules are:
- Nitro (NitroModules, NitroMmkv with Tencent MMKV's core, NitroEpub, NitroTts);
- op-sqlite;
- expo-modules-core;
- Reanimated 4 and Worklets;
- react-native-screens, gesture-handler;
- the codegen libraries of keyboard-controller, screens, svg and safe-area-context.

The simulator service registers it from GitHub with
`{"release":{"repository":"lnreader/lnreader","phoneAsset":"LNReader-{tag}-x86_64.apk","versions":3}}`.

It needed:

- **SoLoader by shape.** R8 renamed `SoLoader.loadLibrary` (to `t`/`u`) and its
  `ExternalSoMapping`, so a shadow matched by name never ran. The converter now replaces the body
  of SoLoader's public static `(String)boolean` and `(String, int)boolean` with a call to
  `SoLoaderHost`, which finds the mapping by its shape. `SoLoaderHost` also loads each library's
  `DT_NEEDED` from `java.library.path` first, so libraries provisioned into different
  directories find each other.
- **One `jni.h`.** `JNIEnv` and `JavaVM` appear in C++ signatures across libraries (fbjni's
  `initialize(JavaVM*, ...)`), and the JDK's header names their structs differently from the
  NDK's. Every library, fbjni included, is built against the NDK's header (`shim/jni`).
- **Two JVM rules ART does not have.**
  - React Native's `RootViewManager` calls a default method through an interface it only
    inherits. The converter makes that interface a direct one.
  - react-native-keyboard-controller declares `package java.com.reactnativekeyboardcontroller`
    by mistake. The JVM refuses an app class in `java.*`, so relocation always moves such
    classes (`composeai/relocated/java/...`).
- **Module builds** (`modules.py`) from each module's own x86_64 CMake configuration, with these
  shims:
  - `liblog`, `libandroid` and `libjnigraphics`;
  - `AHardwareBuffer` and `ATrace`;
  - lld for `--icf`;
  - MMKV's core at the version its prefab headers pin.

Not built yet:
- Fresco's optional decoders (`gifimage`, `avif_android`, `static-webp`, `native-filters`,
  `native-imagetranscoder`, `animation-decoder-gif`);
- `zstd-kmp`.

Nothing on the first screen loads them.

## Kept for good: archives indexed by build ID

Host builds are released and listed in `host-natives/index.json`, so the simulator downloads
them with no `--jvm-opt`. The workflow `host-natives-react-native.yml` takes an app's repository,
tag and APK. `build-app.sh` then:
1. builds the app for x86_64;
2. runs `spike.sh` and `modules.py`;
3. runs `package.py`, which writes two archives:
   - `host-natives-react-native-<rn>`: React Native's own libraries and the LLVM C++ runtime,
     released once per React Native version;
   - `host-natives-react-native-<app>-<versionName>-<versionCode>`: the app's own modules, `libappmodules` and
     codegen libraries.

`index.py add-react-native` records each library as `buildIdOnly`, with the GNU build IDs of the
APK's own copies. The CLI then serves a library only to an APK carrying exactly that build. Each
app version adds its own builds and nothing is replaced, so old APKs keep running. A later app on
the same React Native version records its build IDs against the archive already released.

Checked locally:
1. Packaged LNReader 2.1.4 (6.1 MB core, 10.0 MB app).
2. Indexed it with `COMPOSE_PREVIEW_HOST_NATIVES_INDEX` pointing at the local index.
3. Served the archives over local HTTP.
4. All 22 libraries were provisioned, checked against their sha256, and loaded.

The builds come from Ubuntu 24.04 (glibc 2.39), which is the oldest glibc they run on.

## Not done, or not working yet

- **Fast Refresh.** An edit to `App.tsx` while the app ran did not appear within 12 seconds. Each
  new launch fetches the edited bundle, so the edit loop works by relaunching. Whether the HMR
  websocket connects, and what `DevSupportManager` needs (it shells out to `getprop` for the dev
  server host, which fails and falls back to `localhost`), is the next thing to look at.
- **Exit.** When the simulator JVM shuts down, a C++ destructor runs fbjni on a thread with no JNI
  environment and the process aborts (exit 134). Everything before that is unaffected. A device
  kills the process rather than running exit handlers, so the simulator could do the same for a
  React Native app.
- **Release APKs**: these run (LNReader above). The bytecode version must match the host
  `libhermesvm` exactly, which the pinned tag gives.
- **Other platforms.** Only Linux x86_64 was tried. macOS arm64 needs the same build against Apple
  clang's libc++; `host.cmake`'s `ANDROID_ABI` would need to become `arm64-v8a` for Boost's
  assembly.
- **Libraries with native code.** Expo, Reanimated/Worklets, react-native-screens, MMKV and
  Nitro run, as in LNReader above. Skia and other GPU libraries stay out, as in the
  native-libraries survey.
- **`ApkBlockers`** still lists a React Native APK as a `framework` blocker. That is right until a
  launch can find host builds through the index, at which point the finding goes away by itself.

## Toward a recipe

The template's libraries split into two kinds, and they need different delivery:

1. **React Native's own libraries**: `libfbjni`, `libhermesvm`, `libjsi`, `libreactnative`,
   `libhermestooling` and `libimagepipeline`. These are fixed per React Native version, so they
   fit the existing host-natives model:
   - one recipe per React Native minor version, released and listed in `index.json`;
   - matched to the APK by the GNU build ID of its `libreactnative.so`, else by version.
   - React Native ships a minor version about every two months.
2. **The app's own libraries**: `libappmodules` and the `libreact_codegen_*` of its autolinked
   libraries. These are compiled from the app's code, so no index can hold them:
   - **From a project.** `--project` already drives the app's Gradle build. For a React Native app
     it would also build these against the cached host prefab packages. That is seconds once
     part 1 is cached.
   - **Expo Go.** Its APK is one fixed build per Expo SDK, with a fixed set of native modules and
     no app C++. Every library it carries could be in the index, so any Expo Go–compatible project
     would run from its Metro URL with no APK built at all. This is the cheapest broad target.

The order this suggests:
1. Fix Fast Refresh and the exit abort.
2. Make React Native's own libraries a recipe for the current minor version.
3. Add `--project` builds for the app's libraries.
4. Then Expo Go.

## Reproduce

```sh
npx @react-native-community/cli@latest init RnSpike --pm npm
(cd RnSpike/android && ./gradlew assembleDebug -PreactNativeArchitectures=x86_64)
host-natives/react-native/spike.sh RnSpike /tmp/rn-host     # prints /tmp/rn-host/lib
(cd RnSpike && npx react-native start) &
android-simulator RnSpike/android/app/build/outputs/apk/debug/app-debug.apk --control stdio \
  --jvm-opt -Djava.library.path=/tmp/rn-host/lib:/usr/lib/llvm-18/lib
```

The script's header lists what the host needs (clang, libc++, ICU, Boost 1.83, JDK 21).
