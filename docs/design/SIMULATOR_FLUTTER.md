# Flutter apps in the simulator

**Status: in, Linux x86_64, debug APKs, 2026-12-10; in a simulator service, 2026-12-11.** A Flutter 3.50.2 debug APK (the
`flutter create` template plus a `MethodChannel`) runs in the simulator on Linux x86_64 with no
flags:
- the Dart code runs on Flutter's own engine, built for Linux, at the APK's engine revision;
- the APK's Java side (`FlutterActivity`, `FlutterView`, plugins, `MethodChannel` handlers) runs on
  Robolectric as any other app's does;
- `screenshot`, `tap`, `hierarchy` and the window work on it.

| The template at start | After two `tap desc=Increment` |
| --- | --- |
| ![The Flutter template's counter page in the simulator](evidence/simulator-flutter/template-start.png) | ![The same page with the counter at 2](evidence/simulator-flutter/counter-tapped.png) |

The two text lines above the counter come from the app: `Java says: …` is a `MethodChannel` call
answered by `MainActivity` in Kotlin (`Build.MODEL` and `SDK_INT` as the simulator reports them),
and `Dart: android / android` is `Platform.operatingSystem` and `defaultTargetPlatform`. The
`hierarchy` from the same run is in
[`evidence/simulator-flutter/hierarchy.json`](evidence/simulator-flutter/hierarchy.json).

## Why not the APK's own engine

[`SIMULATOR_NATIVE_LIBRARIES.md`](SIMULATOR_NATIVE_LIBRARIES.md#out-of-scope-frameworks-that-are-the-app)
put Flutter out of scope as "a framework that is the app": unlike React Native
([`SIMULATOR_REACT_NATIVE.md`](SIMULATOR_REACT_NATIVE.md)), it does not mount Android Views, it
draws every pixel itself. Two routes looked possible:

1. **The APK's `lib/x86_64/libflutter.so` on the bionic route**
   ([`SIMULATOR_BIONIC.md`](SIMULATOR_BIONIC.md)). It fails at load: the Android engine links
   `libGLESv2.so`, `libEGL.so`, `libandroid.so` and Vulkan, and draws into an `ANativeWindow`.
   Standing all of that in would be a GPU stack for one library.
2. **Flutter's Linux engine, behind the Android engine's JNI surface.** Flutter publishes, for every
   engine revision, `linux-x64-embedder.zip`: `libflutter_engine.so` with the
   [embedder API](https://github.com/flutter/flutter/blob/main/engine/src/flutter/shell/platform/embedder/embedder.h)
   and a software renderer. The Android embedding (Java, in the APK's dex) talks to its engine
   only through `io.flutter.embedding.engine.FlutterJNI`'s natives. A host library that registers
   those natives over the embedder API makes the Java side believe it has its engine.

This takes route 2. The Dart code is the same kernel either way: a debug APK carries the app as
`assets/flutter_assets/kernel_blob.bin`, which any engine of the same revision runs in JIT mode.

## How it fits together

```
APK dex (FlutterActivity, FlutterView, FlutterJNI, plugins)      on Robolectric
        │  FlutterJNI natives (42)
        ▼
lib-flutter/libflutter.so   host-natives/flutter/shim/flutter_shim.cc   (this repo, ~90 KB)
        │  dlopen + FlutterEngineGetProcAddresses
        ▼
<cache>/flutter/<engine rev>/libflutter_engine.so + icudtl.dat   (Flutter's Linux embedder)
```

- **Provisioning** (`FlutterHostEngine.prepare`, at launch). A Flutter APK is one with
  `lib/<abi>/libflutter.so`. Its engine revision is not in the manifest, so the launcher reads
  every NUL-terminated 40-hex string in that library and asks
  `storage.googleapis.com/flutter_infra_release/flutter/<rev>/linux-x64/linux-x64-embedder.zip`
  for each until one exists (`FLUTTER_STORAGE_BASE_URL` overrides the host, as for the `flutter`
  tool). The engine (43 MB) and the ICU data are cached once per revision under
  `${XDG_CACHE_HOME:-~/.cache}/composeai/host-natives/flutter/<rev>/`. The ICU data is not in the
  zip; it comes out of the APK's own `libflutter.so`, which embeds it as
  `_binary_icudtl_dat_start`/`_size`. `--offline` uses the cache only.
- **The shim** (`lib-flutter/libflutter.so`, shipped with the distribution and first on
  `java.library.path`, so `System.loadLibrary("flutter")` finds it before any bionic route). It
  `dlopen`s the engine named by `-Dcomposeai.simulator.flutter.engine` and takes every entry point
  through `FlutterEngineGetProcAddresses`. The embedder API versions its structs by
  `struct_size`, so one shim build serves every revision it has been tried against.
- **Threads.** The engine's platform task runner is the Android main looper: the engine posts a
  task through `FlutterHost.post`, which runs it with `FlutterHost.runTask` on the main `Handler`
  at its target time. The UI, raster and IO runners are the engine's own threads. Everything the
  Android engine would call back on the platform thread (platform messages, first frame,
  semantics) arrives there.
- **Frames.** Software rendering: each frame is a BGRA buffer that the shim hands to
  `FlutterHost.present`, which posts it to the `FlutterView`'s `Surface` through
  `SimulatorShadowSurfaceView`, the same path a `SurfaceView` app draws through. The first frame
  calls `FlutterJNI.onFirstFrame`, so the splash goes and `FlutterUiDisplayListener`s fire.
- **Platform messages and channels** both ways, with the Android engine's reply-id contract.
  `MethodChannel`, `EventChannel`, `BasicMessageChannel` and every plugin built on them work
  unchanged.
- **Input.** `FlutterJNI.nativeDispatchPointerDataPacket` gets Android's packed pointer records; the
  shim converts them to `FlutterPointerEvent`s. `tap` was checked; drags and scrolls take the same
  path. Key events and text input are platform messages (`flutter/keyevent`, `flutter/textinput`),
  as on Android, so they pass through unchanged.
- **Display.** With each viewport change the shim reports one display (the whole surface, its
  pixel ratio, 60 Hz) through `FlutterEngineNotifyDisplayUpdate`, then the view's metrics on it.
  Android's engine always reports the screen; without it `PlatformDispatcher.displays` is empty
  and `FlutterView.display` throws `Bad state: No element`, which apps that pick a refresh rate or
  read the display's size (Wonderous) hit at startup.
- **Viewport.** Size and pixel ratio pass through. The embedder API has no view padding or insets,
  so the shim lays the frame out inside the system bars' safe area and stretches the edges under
  them. `FLUTTER_HOST_EDGE_TO_EDGE=1` passes the full window instead.
- **Accessibility.** The engine's semantics tree arrives through `update_semantics_callback2` and
  is re-encoded in the byte format the Android `AccessibilityBridge` reads, so `FlutterView`'s own
  bridge builds the `AccessibilityNodeInfo`s. Semantics are always on: the simulator runs with
  accessibility off, and `hierarchy` and `tap desc=…` read the tree through that bridge
  (`FlutterHost.provider`).
- **Platform identity.** The Linux engine reports `Platform.operatingSystem == "linux"`. Apps branch
  on it (and `defaultTargetPlatform` follows it), so the shim patches the engine's
  `Platform_OperatingSystem` native in memory to answer `"android"`, after checking the exact
  instruction bytes it expects; on any mismatch it logs and leaves it. `FLUTTER_HOST_LINUX=1`
  skips the patch.

## In a simulator service

A service ([`simulator/service`](../../simulator/service)) runs apps through the launch library
(`AppSimulatorLauncher`), not the CLI's `launch`, and its jails have no network, so nothing is
downloaded at launch. The engine is provisioned ahead of time into the directory the service
already reads host builds from (`SIM_HOST_NATIVES_DIR`):

```
android-simulator host-natives --dir /opt/host-natives --platform linux-x86_64 \
  --ref v<release> --flutter-engine <engine revision>      # or --apk <flutter-debug.apk>
```

That fills `<dir>/flutter/<revision>/` (`libflutter_engine.so`, `icudtl.dat` from the same
revision's `linux-x64/artifacts.zip`, and `.complete`, written last). At launch,
`FlutterEngines.resolve` puts the distribution's `lib-flutter/` first on a Flutter debug APK's
`java.library.path` and names the engine for its revision in
`-Dcomposeai.simulator.flutter.engine`; an APK whose revision is not provisioned logs which one it
needs and fails at `System.loadLibrary("flutter")`, as before. The CLI's `launch` reads the same
directory when `COMPOSE_PREVIEW_HOST_NATIVES_DIR` names it, before its cache.

An app's `google_fonts` fetches have no network either; a service with `SIM_FONTS_DIR` fills them
from its Google Fonts cache, read from the failure `google_fonts` logs and seeded into the app's
files directory before a later launch's Dart code runs
([SIMULATOR_SERVICE.md](../SIMULATOR_SERVICE.md#google-fonts)).

The engine revision is the Flutter SDK's (`bin/internal/engine.version`): an app has to be built
with a Flutter whose engine the service provisions. Wonderous (gskinnerTeam/flutter-wonderous-app,
Flutter 3.50.3, a debug build) in a service, from its provisioned engine:

| The intro, in a service session | The home screen, after the intro (CLI) |
| --- | --- |
| ![Wonderous's intro in a simulator-service session](evidence/simulator-flutter/wonderous-service.png) | ![Wonderous's Great Wall page](evidence/simulator-flutter/wonderous-home.png) |

## Controls

| | |
| --- | --- |
| `ANDROID_SIMULATOR_FLUTTER=off` | No host engine; the APK's `libflutter.so` is not loaded either, and `--blockers` reports the framework |
| `ANDROID_SIMULATOR_FLUTTER=<dir>` | An engine directory (`libflutter_engine.so`, `icudtl.dat`) instead of the download |
| `host-natives --dir <dir> --flutter-engine <rev>` | Provisions a revision's engine ahead of an offline launch; a Flutter `--apk` provisions its own |
| `FLUTTER_STORAGE_BASE_URL` | Mirror for the engine download |
| `host-natives/flutter/spike.sh <apk> <out>` | The same without the launcher: fetches the engine and builds the shim into `<out>/lib`, for `--jvm-opt -Djava.library.path=<out>/lib` |

## What doesn't

- **Release and profile APKs.** They carry AOT snapshots (`libapp.so`), which only an engine built
  in the same mode and for the same target can run. Flutter publishes the Linux embedder in debug
  mode only, and the release GTK engine does not export the embedder API. A source-built release
  embedder could run a Linux AOT build of the same app, not the APK's Android one. The launcher
  provisions only for APKs with `assets/flutter_assets/kernel_blob.bin`, and logs why for the rest.
- **Hosts other than Linux x86_64.** The macOS embedder is a framework with a different shape
  (`FlutterEmbedder.framework`), and there is no Linux arm64 embedder zip. Both are the same shim
  with a different provisioning step.
- **Textures, platform views, `FlutterEngineGroup.spawn` and deferred components.** Texture
  registration logs and does nothing (so `video_player`, `camera` and `webview_flutter` render
  nothing in their area); `spawn` throws `UnsupportedOperationException`.
- **GPU rendering.** Frames come from the embedder's software renderer, not from Impeller on a GPU,
  so pixel output is close to, not identical to, a device's.
- **Native code in plugins, on the bionic route.** A plugin's own `.so` goes the way of every other
  app library. On the ELF loader
  ([SIMULATOR_NATIVE_LIBRARIES.md](SIMULATOR_NATIVE_LIBRARIES.md)) Dart opens them too
  (`DynamicLibrary.open`, `@Native` functions and native assets): the shim points the engine's
  imports of `dlopen`, `dlsym`, `dlclose` and `dlerror` at functions of its own, which ask the loader
  first and glibc after it. An app with `sqlite3` 3.9.3, a library of its own and
  `path_provider_android` 2.3.2 runs there (Flutter 3.50.4, a debug build).
- **`package:jni`** (`libdartjni.so`), which `path_provider_android` 2.3+ uses in place of a
  Pigeon channel, on the bionic route: the JVM crashes (SIGSEGV at a null address in
  `jni_GetMethodID`, called from `libdartjni.so`'s `init` under `JniPlugin.setClassLoader`) while
  `GeneratedPluginRegistrant` registers plugins; why its lookup comes back null is not yet known. An
  app that pins `path_provider_android: 2.2.23` (the last Pigeon release, as a
  `dependency_overrides` entry) runs. The ELF loader runs it as it is.

## React Native, from the same work

Two things this work needed applied to React Native too:
- `NativeCode.explain` now names the route that runs a framework instead of only saying it can't
  run (React Native: `lib-bionic/` or host builds; Flutter: `lib-flutter/`).
- `--blockers` describes both frameworks by what the simulator does with them on Linux x86_64,
  where before it said only that they were native engines.
