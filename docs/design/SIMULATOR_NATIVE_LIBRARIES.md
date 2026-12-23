# Native libraries in the simulator

**Survey and status.** The survey was measured 2026-11-03 against Google Maven and Maven Central; the
status is as of 2026-11-04. Tracks [#6342](https://github.com/yschimke/compose-ai-tools/issues/6342)
and [#6411](https://github.com/yschimke/compose-ai-tools/issues/6411).

`compose-preview launch` runs an APK's code on the host JVM, so it cannot load the APK's
`lib/<abi>/*.so` files. Those files are Android ELF binaries linked against bionic. This page records
which common libraries ship native code, what each one does when its library fails to load, and which
of four fixes applies to it. Then it describes the mechanism that now serves host builds to
`launch`, the libraries it covers, and what remains.

## Summary

- **Few libraries are affected, and most degrade on their own.** Of 1,909 AndroidX artifacts, 20 ship
  `.so` files. Among the common third-party libraries surveyed below, the four NDK crash reporters
  (Sentry, Crashlytics, Bugsnag, Datadog) all catch the load failure and carry on without native
  crash capture. DataStore falls back to an in-process counter.
- **One library breaks nearly every Compose app: graphics-path 1.0.1.** Every stable Compose UI up
  to 1.12.1 pins it, and it loads its library unconditionally. A host build published from this
  repository fixes it (see [graphics-path](#the-graphics-path-host-build)).
- **`launch` now serves host builds** from an index read at run time
  ([how it works](#how-launch-serves-host-builds)). It covers graphics-path, AndroidX sqlite-bundled
  and Ink, zstd-jni, JNA, libsignal, libGDX (`gdx`, `gdx-freetype`, `gdx-box2d`) and Mindustry's Arc (`arc`,
  `arc-freetype`). `samples/host-natives` exercises all of them: 7 of 7 checks
  pass in the simulator (see [the test app](#the-test-app)).
- **Rive draws.** `host-natives/rive` builds `librive-android` from rive-android's sources.
  `RiveAnimationView` uses its Canvas renderer, and the simulator's `TextureView` takes the frames
  Rive draws with `Surface.lockCanvas`; the Compose API (`app.rive.Rive`) uses its GL renderer on
  the host's own EGL: Mesa on Linux, ANGLE (over Metal) shipped beside the library on macOS
  ([the rive-android host build](#the-rive-android-host-build)).
- **Several more libraries have an upstream host build at the same version**: Realm Kotlin,
  ObjectBox and ONNX Runtime. Each has an open issue for what stands in the way.
- **Conscrypt needs nothing.** The simulator never loads the APK's `org.conscrypt` classes;
  Robolectric's runtime carries `conscrypt-openjdk-uber`, which brings its own library.
- **The libraries that fail hard with no host build** are MMKV, SQLCipher, ML Kit's bundled models,
  LiteRT/TensorFlow Lite and MediaPipe. So are GPU, camera and media libraries (graphics-core, WebGPU,
  Filament, MapLibre, WebRTC), but those need surfaces the simulator doesn't have anyway, so a
  library wouldn't help ([GPU and engine apps](#gpu-and-engine-apps)).

## What the simulator does today

Recorded in #6342 and handled by `simulator/host/.../NativeCode.java`:

- **Where the lookup happens:** an app's `System.loadLibrary("x")` searches the simulator JVM's real
  `java.library.path`. The APK's classes are converted from dex but not rewritten around library
  loading, except in a launch with the [ELF loader](#the-elf-loader).
- **What is on that path:** the host builds `launch` provisions for the APK, ahead of the JVM's
  default ([how](#how-launch-serves-host-builds)).
- **When it fails:** `UnsatisfiedLinkError`. The simulator names the library on stderr. On the
  control channel it sends an `error` event with `kind` `native` rather than exiting silently.
- **What the app sees of its environment:**
  - `Build.SUPPORTED_ABIS` leads with the host ABI.
  - `applicationInfo.nativeLibraryDir` is a real (empty) directory, so SoLoader and ReLinker don't
    fail on a null path.
- **Class-loader binding:** a JNI library binds to the class loader of the class that loads it. The
  load happens in the app's own class, inside the simulator's sandbox class loader, so a library
  placed on `java.library.path` binds correctly with no rewriting. Each simulator is its own JVM, so
  there's no clash between apps.

## Four ways to handle a native library

| | Strategy | When it applies | Cost per library |
| --- | --- | --- | --- |
| A | **Nothing.** | The library gates its load on Dalvik, or catches the error and degrades. | None |
| B | **Upstream host build.** Fetch the host artifact at the APK's exact version and put its library on `java.library.path`, renaming it if the Android name differs. | A JVM or desktop artifact exists with the same JNI surface. | A table entry |
| C | **Build from source here**, on the [host-natives line](../RELEASING.md#the-host-natives-binaries). | The source is open, there's no host build, and the native code doesn't depend on Android-only APIs it actually reaches. | A build recipe plus a verification suite |
| D | **JVM stand-in.** Shadow the library's Java API in the simulator. | The native code is an engine behind a small Java API. | Code in `:simulator-host` |

AppSearch already uses D: `AppSearchSessions.java` stands in for its native search library, Icing.
graphics-path uses C. Everything else below is A, B or out of scope.

Versions must match exactly for B and C. JNI symbol sets change between releases, and a library
registering natives in `JNI_OnLoad` fails on the first missing class or method. For AndroidX, the
version comes from the APK's `META-INF/androidx.<group>_<artifact>.version` file. Third-party
libraries have no such convention; see [open questions](#open-questions).

## AndroidX

These are all 20 AndroidX artifacts that ship `.so` files, using the latest version of each as of the
survey. Two of them, `sqlite-bundled-jvm` and `ink-nativeloader-jvm`, are host builds and appear in
the "Host build" column. "Load site" is the method that calls `System.loadLibrary`, read from the bytecode. "Handler"
means that method, or a caller I checked, catches `UnsatisfiedLinkError` or a supertype.

| Artifact (stable / newest checked) | Load site | Off Android | Host build | Strategy |
| --- | --- | --- | --- | --- |
| `graphics:graphics-path` 1.0.1 | `PathIteratorImpl.<clinit>`, no handler | **Fails at first `Path.iterator()`**; every stable Compose UI ≤ 1.12.1 pins 1.0.1 | Built here | **C: served** (`host-natives-graphics-path-1.0.1-r2`) |
| `graphics:graphics-path` 1.1.0 | Same class, gated on `java.vm.name == dalvik` | Works; Kotlin fallback | Not needed | A |
| `datastore:datastore-core-android` 1.3.0 | `SharedCounter.Factory.<clinit>`, Dalvik check, catches `Throwable` | Works; in-process counter | None | A |
| `appsearch:appsearch-local-storage` 1.1.0 / 1.2.0-alpha02 | `IcingLibraryLoader.loadLibrary`, no handler | Would fail | None | **D: done** (`AppSearchSessions`) |
| `sqlite:sqlite-bundled-android` 2.7.1 / 2.8.0-alpha03 | `NativeLibraryLoader.loadLibrary`, no handler | **Fails at first connection** | `sqlite-bundled-jvm`: linux x64/arm64, macOS arm64, windows x64 | **B: served** (2.5.0–2.7.1) |
| `ink:ink-nativeloader-android` 1.0.0 / 1.1.0-alpha10 | `NativeLoader.loadSynchronous`, no handler | **Fails at first Ink use** | `ink-nativeloader-jvm`: linux x86_64 at 1.0.0; plus macOS arm64 at 1.1.0-alpha10 | **B: served** (1.0.0) |
| `tracing:tracing-perfetto-binary` 1.0.1 | `PerfettoNative.loadLib`, no handler | Fails only if Perfetto tracing is switched on | None | A in practice |
| `camera:camera-core` 1.6.2 / 1.7.0-rc01 | `ImageProcessingUtil`, `SurfaceUtil` static blocks, no handler | Fails when those classes load | None | Out of scope (no camera) |
| `graphics:graphics-core` 1.0.4 / 1.1.0-beta01 | Four binding classes (`JniBindings`, `EGLBindings`, `SyncFence*`), no handler | Fails at first front-buffer/EGL use | None | Out of scope (GPU) |
| `media3:media3-effect` 1.12.0-alpha02 | `HardwareBufferJni`; none in 1.11.1 stable | Fails in the hardware-buffer effect path | None | Out of scope (GL effects) |
| `webgpu:webgpu` 1.0.0-alpha06 | `Util.<clinit>`, `WebGpuUtils.initLibrary`, no handler | Fails | None | Out of scope (GPU) |
| `xr.runtime:runtime-openxr`, `xr.arcore:arcore-openxr` 1.0.0 | `OpenXrInstanceManager.initialize` catches `UnsatisfiedLinkError` | Degrades | None | A |
| `benchmark:benchmark-common` 1.5.0 | `BlackHole`, `CpuCounterJni` static blocks | Test-only | None | Out of scope |
| `games:games-*` (5 artifacts) | Prefab only, for the app's own C++ | Only the app's own native code uses them | None | Out of scope |

Notes:

- **sqlite-bundled:** the 2.7.1 Android loader calls `System.load(<path>/<name>)` when the system
  properties `androidx.sqlite.driver.bundled.path` and `androidx.sqlite.driver.bundled.name` are
  both set. Otherwise it calls `System.loadLibrary("sqliteJni")`. So either a property pair or
  `java.library.path` works.
  - #6342 found that the Android and JVM builds register their natives against the same classes.
  - There's no macOS x86_64 host build.
- **Ink:** #6342 found that the Android arm64 library and both 1.1.0-alpha10 host libraries export
  the same 343 `Java_androidx_ink_*` symbols. The stable 1.0.0 host jar is Linux-only, and no
  version has macOS x86_64.
- **DataStore:** the fallback only helps if R8 left it in. Its source comment says the Dalvik check
  exists so R8 can strip the fallback from release builds. A minified APK may therefore load the
  library unconditionally. This is inferred and not checked against a real minified APK. Debug
  APKs, which the simulator usually runs, aren't minified.

## Third-party libraries

These are the common open and commercial Android libraries that ship natives, plus a few frequently
assumed to and checked not to. The artifacts and their contents were read from Maven at the latest
stable version. "Host build" means an artifact at the **same version** that contains desktop
libraries.

### Storage

| Library (artifact, version) | Natives (ABIs) | Load site and handler | Host build | Strategy |
| --- | --- | --- | --- | --- |
| SQLCipher (`net.zetetic:sqlcipher-android` 4.20.0; legacy `android-database-sqlcipher` 4.5.4) | `libsqlcipher.so` (4 ABIs) | No load in the library's classes; the app loads it (Element X: `SqlCipherDriverFactory.<clinit>`, while `Application.onCreate` runs) | None | **C: built here** for `sqlcipher-android` (`host-natives/sqlcipher`, Linux x86_64; [the sqlcipher host build](#the-sqlcipher-host-build)); the legacy artifact is not covered |
| MMKV (`com.tencent:mmkv` / `mmkv-static` 2.4.3) | `libmmkv.so` (**arm64-v8a, x86_64 only**) | `MMKV.tryLoadNativeLib`, no handler | None | C candidate ([#6420](https://github.com/yschimke/compose-ai-tools/issues/6420)) |
| Realm Java (`io.realm:realm-android-library` 10.19.0) | `librealm-jni.so` | `RealmCore.loadCorrectLibrary` catches `Throwable`, tries variants | None | Out of scope (SDK deprecated) |
| Realm Kotlin (`io.realm.kotlin:cinterop-android` 3.0.0) | `librealmc.so` | `loadAndroidNativeLibs`, no handler | `cinterop-jvm` 3.0.0: linux, macOS, windows, same name `realmc` | B (SDK deprecated; [#6419](https://github.com/yschimke/compose-ai-tools/issues/6419)) |
| ObjectBox (`io.objectbox:objectbox-android` → `objectbox-android-db` 5.4.2) | `libobjectbox-jni.so` | `NativeLibraryLoader.<clinit>`, checks `os.name`/`java.vendor`, catches `UnsatisfiedLinkError` | `objectbox-linux`, `-linux-arm64`, `-macos`, `-windows` 5.4.2 | B ([#6418](https://github.com/yschimke/compose-ai-tools/issues/6418)) |
| SQLDelight (`app.cash.sqldelight:android-driver` 2.4.1), Room with framework SQLite | None | | | Not affected |

ObjectBox's loader checks `os.name` and `java.vendor` for Android. On the host JVM the check fails,
so it looks for its desktop library name (`objectbox-jni-linux-x64`, `-macos`) rather than the
Android one. That's inferred from the loader's string constants and not run. If it holds, the host
artifact's library works under its own name.

### Security and crypto

| Library | Natives | Load site and handler | Host build | Strategy |
| --- | --- | --- | --- | --- |
| Conscrypt (`org.conscrypt:conscrypt-android` 2.8.0) | `libconscrypt_jni.so` | `NativeCryptoJni.init` from `NativeCrypto.<clinit>`, which catches `UnsatisfiedLinkError` | `conscrypt-openjdk-uber` 2.8.0: linux x86_64/aarch_64, osx x86_64/aarch_64, windows; library named `conscrypt_openjdk_jni-<os>-<arch>` | **Not needed**: the simulator uses Robolectric's own Conscrypt |
| libsignal (`org.signal:libsignal-android` 0.86.5) | `libsignal_jni.so` | In the shared client classes | `libsignal-client` 0.86.5: linux amd64, macOS amd64/aarch64, windows; arch-suffixed names | **B: served**, saved under the Android name (0.86.1–0.86.5) |
| Matrix Rust SDK (`org.matrix.rustcomponents:sdk-android` 26.12.02), Element X | `libmatrix_sdk_ffi.so`, loaded by `System.loadLibrary` (Element X's `org.matrix.rustsdk.Android`) and through JNA (UniFFI) | `Android.<clinit>` from `PlatformInitializer`, whose `runCatchingExceptions` lets `UnsatisfiedLinkError` through | None | **C: built here** (`host-natives/matrix-sdk-ffi`, Linux x86_64), one build per sdk-android release ([the matrix-sdk-ffi host build](#the-matrix-sdk-ffi-host-build)) |
| lazysodium (`com.goterl:lazysodium-android` 5.2.0) | `libsodium.so`, loaded through JNA | Through JNA | `lazysodium-java` 5.2.0 bundles libsodium for linux, macOS, windows | B (with JNA) |
| RootBeer (`com.scottyab:rootbeer-lib` 0.1.2) | `libtoolChecker.so` | `RootBeerNative.<clinit>` catches `UnsatisfiedLinkError` | None | A (native check skipped) |
| Tink (`tink-android` 1.24.0), Play Integrity 1.6.0, SafetyNet 18.1.0 | None | | | Not affected |

On Conscrypt: `NativeCrypto` declares the same 369 natives in the Android and OpenJDK artifacts at
2.8.0, but the simulator never uses the APK's copy. `SimulatorSandbox` does not acquire
`org.conscrypt`, so those classes come from the runtime classpath, where Robolectric carries
`conscrypt-openjdk-uber` (2.6.2 today), which loads its own desktop library. `samples/host-natives`
installs the provider and digests with it, and passes with no index entry.

### Crash reporting and observability

All four crash reporters degrade: the app runs, and only native crash capture is lost.

| Library | Natives | Handler (verified in bytecode) |
| --- | --- | --- |
| Sentry (`io.sentry:sentry-android` 8.62.0 → `sentry-android-ndk` → `sentry-native-ndk` 0.17.x) | `libsentry.so`, `libsentry-android.so` | `io.sentry.android.ndk.SentryNdk`'s static loader lambda catches `Throwable` |
| Firebase Crashlytics NDK (`firebase-crashlytics-ndk` 21.0.1) | `libcrashlytics*.so` (4 libraries) | `JniNativeApi.<clinit>` catches `UnsatisfiedLinkError` |
| Bugsnag NDK (`bugsnag-plugin-android-ndk` 6.28.0) | `libbugsnag-ndk.so` | `bugsnag-android-core`'s `LibraryLoader.loadLibInternal` catches `UnsatisfiedLinkError` |
| Datadog NDK (`dd-sdk-android-ndk` 3.16.0) | `libdatadog-ndk.so` | `NdkCrashReportsFeature.loadNativeLibrary` catches `UnsatisfiedLinkError` |

`firebase-crashlytics` (without NDK) and `firebase-perf` ship no natives.

### Images, media and rendering

| Library | Natives | Load site and handler | Strategy |
| --- | --- | --- | --- |
| Fresco (`imagepipeline-native`, `animated-gif`, `nativeimagetranscoder` 3.9.0) | `libimagepipeline.so` and others | Through SoLoader, whose 0.12.1 `loadLibraryOnNonAndroid` calls `System.loadLibrary` | Not checked whether Fresco's default pipeline needs them |
| libGDX (`com.badlogicgames.gdx:gdx-platform`, `gdx-freetype-platform`, `gdx-box2d-platform` 1.14.1) | `libgdx.so`, `libgdx-freetype.so`, `libgdx-box2d.so` | `GdxNativesLoader.load` from the Android backend, `Box2D.init`; Shattered Pixel Dungeon catches the error and shows its own "failed to access some of its internal code" screen | **B: served** (1.9.10–1.14.2): each `-platform` artifact's `natives-desktop` jar (`libgdx64.so`, `libgdxarm64.so`/`.dylib`, `gdx64.dll`), the same JNI symbols as the Android build (checked at 1.9.14 and 1.14.1); recognised by the build IDs of the `natives-<abi>` jars. The game then draws through `HostGl` |
| Arc, Mindustry's libGDX fork (`com.github.Anuken.Arc:natives-desktop`, `natives-freetype-desktop` on JitPack) | `libarc.so`, `libarc-freetype.so` | `ArcNativesLoader.load`, no handler | **B: served** (152.1–160.8), from JitPack; the same JNI symbols as Mindustry's own at 160.8. F-Droid builds Mindustry from source, so no build ID matches: the newest build is served, with a warning |
| Rive (`app.rive:rive-android` 11.17.0) | `librive-android.so`, `libc++_shared.so` (a dependency, never loaded by name) | `Rive.NativeLoader` logs, then rethrows `UnsatisfiedLinkError` from `Rive.init` | **C: built here** (`host-natives/rive`, Linux and macOS): the Canvas renderer, and the GL renderer (Compose API) on the host's OpenGL ES |
| Filament (`filament-android`, `gltfio-android` 1.77.3), SceneView 4.65.0 | `libfilament-jni.so`, `libgltfio-jni.so` | `Filament.<clinit>`, no handler | Out of scope (GPU) |
| MapLibre (`org.maplibre.gl:android-sdk` 2026.11.2-globe) | `libmaplibre.so` | `SystemLibraryLoader.load`, no handler | Out of scope (GPU) |
| WebRTC (`io.getstream:stream-webrtc-android` 1.3.10) | `libjingle_peerconnection_so.so` | `NativeLibrary.DefaultLoader.load`, no handler | Out of scope (camera, audio) |
| OpenCV (`org.opencv:opencv` 5.0.0) | `libopencv_java5.so`, `libc++_shared.so` | `StaticHelper.loadLibrary` catches `UnsatisfiedLinkError`; `OpenCVLoader.initLocal()` returns false | No same-version host build (`org.openpnp:opencv` is 4.9.0 and unofficial) |
| PDFium (`io.legere:pdfiumandroid` 2.0.3 → `pdfiumandroid-core`) | `libpdfium.so`, `libpdfiumandroid.so` | Not checked | No host build |
| Coil 3.6.3, Glide 5.0.9, Lottie 6.7.1 | None | | Not affected |

### Machine learning

| Library | Natives | Load site and handler | Host build |
| --- | --- | --- | --- |
| ML Kit barcode, bundled (`com.google.mlkit:barcode-scanning` 17.3.0) | `libbarhopper_v3.so` | `BarhopperV3` constructor, no handler | None |
| ML Kit text, bundled (`text-recognition` 16.0.1 → `text-recognition-bundled-common` 17.0.0) | `libmlkit_google_ocr_pipeline.so` | Not checked | None |
| ML Kit, unbundled (`play-services-mlkit-barcode-scanning` 18.3.1) | None; the model runs in Play services | | Not applicable: the simulator reports Play services APIs as unavailable |
| LiteRT (`com.google.ai.edge.litert:litert` 2.3.2, Google Maven) | `libLiteRt.so` (arm64-v8a, armeabi-v7a, x86_64) | Not found as a direct call | None on Maven |
| TensorFlow Lite (`org.tensorflow:tensorflow-lite` 2.17.0) | Not read: the survey couldn't open the archive | | None on Maven |
| MediaPipe (`tasks-genai` 0.10.35; `tasks-vision` 1.2.2 has none itself) | `libllm_inference_engine_jni.so` | Not checked | None |
| ONNX Runtime (`onnxruntime-android` 1.31.1) | `libonnxruntime.so`, `libonnxruntime4j_jni.so` | `OnnxRuntime` checks `java.vendor` for Android and honours `onnxruntime.native.*` properties | `onnxruntime` 1.31.1: linux x64/aarch64, macOS aarch64, windows x64 (**no macOS x86_64**); its Android classes declare 9 telemetry natives the host build lacks ([#6417](https://github.com/yschimke/compose-ai-tools/issues/6417)) |

Running inference in the simulator is unlikely to be worth doing. ONNX Runtime is the exception,
where B is cheap.

### Networking and general-purpose

| Library | Natives | Notes | Strategy |
| --- | --- | --- | --- |
| Cronet, embedded (`org.chromium.net:cronet-embedded` 500.1.0 → `cronet-bundled`) | `libcronet.<chromium-version>.so` | `cronet-fallback` (no natives) is the Java provider | Out of scope; apps that also ship the fallback provider should keep working (not run) |
| zstd-jni (`com.github.luben:zstd-jni` 1.5.7-25) | AAR: `libzstd-jni-1.5.7-25.so`; JAR: 18 desktop builds incl. darwin x86_64/aarch64, linux amd64/aarch64 | One coordinate, both packagings; the version is in the library name | **B: served**, matched by name (1.5.7-18 and later) |
| JNA (`net.java.dev.jna:jna` 5.19.1) | AAR: `libjnidispatch.so`; JAR: 25 desktop builds | `Native.loadNativeDispatchLibrary` has a Dalvik check and honours `jna.boot.library.path` | **B: served**, with `jna.boot.library.path` set (5.14.0 and later) |
| WireGuard (`com.wireguard.android:tunnel` 1.0.20260102) | `libwg-go.so`, `libwg.so`, `libwg-quick.so` | A VPN | Out of scope |
| OkHttp 5.5.1 | None | | Not affected |

### Out of scope: frameworks that are the app

React Native, Flutter and Unity apps draw their UI from a native engine: Hermes plus React Native's
core over SoLoader and fbjni (`com.facebook.fbjni:fbjni` 0.8.1 ships `libfbjni.so`), Flutter's
`libflutter.so`, or Unity's player. The simulator's model of an app as JVM classes drawing through
the Android framework doesn't apply to them.

React Native turned out to be the exception. Its engine computes layout, but it mounts ordinary
Android Views through Java, so the simulator can draw it once its libraries have host builds. A
spike runs the 0.88 template that way:
[`SIMULATOR_REACT_NATIVE.md`](SIMULATOR_REACT_NATIVE.md).

Flutter is the second: it does draw its own pixels, but the Android embedding reaches its engine
only through `FlutterJNI`'s natives. A host shim registers those over Flutter's Linux embedder
engine at the APK's revision, so a debug APK runs on Linux x86_64:
[`SIMULATOR_FLUTTER.md`](SIMULATOR_FLUTTER.md). Unity's player can run too, on Linux x86_64 from
an APK built for x86-64: the bionic route loads its libraries and draws its native OpenGL ES
([`SIMULATOR_UNITY.md`](SIMULATOR_UNITY.md)).

## Platform gaps in upstream host builds

None of the upstream host builds covers every host the simulator runs on:

| Host | Gaps |
| --- | --- |
| linux x86_64 | None among the B candidates |
| linux arm64 | Ink, Realm Kotlin (single `jni/linux` build, not checked which architecture), libsignal; also Robolectric's own native runtime |
| macOS arm64 | Ink before 1.1.0-alpha10 |
| macOS x86_64 | sqlite-bundled, Ink, ONNX Runtime |
| windows x86_64 | Ink; the simulator isn't supported on Windows anyway |

A missing platform is the same as not applying B: the simulator keeps its current clear
`UnsatisfiedLinkError` message.

## How `launch` serves host builds

Shipped in [#6412](https://github.com/yschimke/compose-ai-tools/pull/6412),
[#6415](https://github.com/yschimke/compose-ai-tools/pull/6415) and
[#6422](https://github.com/yschimke/compose-ai-tools/pull/6422). The CLI bundles no binaries and no
versions.

- **The index.** [`host-natives/index.json`](../../host-natives/index.json) maps each library's load
  name to its builds: per platform, an archive URL, its sha256, and the library's path inside it. The
  archive is either one of this repository's `host-natives-<recipe>-<version>` releases or the
  library's own JVM artifact on Maven. `launch` fetches the index from `main` and caches it for a
  day, keyed by its URL; `COMPOSE_PREVIEW_HOST_NATIVES_INDEX` points at another.
- **Choosing a build** (`HostNativesProvision.plan`), for each library the APK carries:
  1. the build whose Android libraries share a **GNU build ID** with the APK's copy. The ID survives
     stripping, so it names the exact binary; the watcher records `androidBuildIds` for every ABI;
  2. the build at the APK's version: its AndroidX `META-INF/*.version` marker, or the version in the
     library's own name (`libraryPattern`; zstd-jni loads `zstd-jni-<version>`);
  3. the nearest version, or the newest when the version is unknown, with a warning.

  `minSdk` and `fixedIn` exclude a library where it would not help (graphics-path below API 34, or
  at 1.1.0 and later).
- **Loading it.** The build is downloaded once, its sha256 checked, and saved under the name the
  APK's code loads, so a desktop build named differently (libsignal's `signal_jni_<arch>`) still
  loads. Each library's directory goes at the front of the simulator's `java.library.path`, and an
  entry's `properties` become system properties (JNA's `jna.boot.library.path`). Every failure logs
  one line and the launch carries on, so the app sees the same `UnsatisfiedLinkError` as before.
- **Offline.** `compose-preview provision --host-natives [--apk <app.apk>]…` fetches the index and
  what each APK needs, or each library's newest build.
- **Keeping it current.** `host-natives/index.py` validates the index (`check --online` downloads and
  verifies every archive), adds new upstream versions and built-here versions whose native API is
  unchanged (`watch`), records new releases (`add-release`), and regenerates
  [`host-natives/ANDROIDX.md`](../../host-natives/ANDROIDX.md), the menu of AndroidX artifacts that
  ship native libraries (`survey`). `host-natives-watch.yml` runs it weekly; each `host-natives-<recipe>.yml`
  publishes a recipe when its tag is new, here and not already indexed from elsewhere (`released`).
  Both open their index changes as PRs. `host-natives-index.yml` closes an open index PR that adds
  nothing to main's index (`adds`, from the PR's merge base): a later PR merged its changes, or it
  only re-hashes a release main already names, at hashes that cannot match. New build IDs, and a
  changed `entry` or `files` at an indexed URL, count as additions.
- **Compatibility.** Every released CLI reads the same file, so a new field must be optional and
  every entry keeps a plain `library`. `HostNativesProvisionTest` parses the index with the first
  released CLI's model.

The [release line](../RELEASING.md#the-host-natives-binaries) has the operational detail.

## The ELF loader

A library with no host build can still run as it is: its machine code is the host's own, and only
the C library and the linker under it differ. The simulator uses
[apksim](https://github.com/aglose/apksim)'s loader
([`host-natives/elfloader`](../../host-natives/elfloader/README.md)). It maps the library in the
JVM's own process, applies its relocations and binds its imports to an Android C library written over
the host's. On Linux x86_64 the older [bionic route](SIMULATOR_BIONIC.md), which has glibc's linker
load the library, still runs with the loader off.

| Host | Default | Libraries it runs |
| --- | --- | --- |
| macOS arm64 | on | `lib/arm64-v8a` ones that no host build serves |
| Linux x86_64 | on, unless `ANDROID_SIMULATOR_BIONIC` names stand-ins | `lib/x86_64` ones that no host build serves; all of a React Native APK's |

`ANDROID_SIMULATOR_ELF_LOADER` is `on`, `off`, or a directory `host-natives/elfloader/build.sh <dir>`
wrote. The distribution carries the loader as `lib-elfloader/<platform>/`, for both hosts, wherever
it is built: `elfloader.yml` publishes them as a release of their own, which the version catalog
pins, and `:simulator-aglose-apksim:stageElfLoader` downloads it. Where the loader's sources differ
from that release's, the build compiles them instead, for its own machine alone
([bumping it](../../host-natives/elfloader/README.md)).

What a launch does:

1. `ElfLoader.prepare` (`:simulator-launch`) extracts the APK's libraries for the host's ABI,
   unmodified, into a cached directory with a copy of the loader. The directory's path is the
   simulator's `composeai.simulator.elf.dir`.
2. `LoadLibraryHook` redirects the app's calls of `System.loadLibrary`, `System.load`,
   `System.mapLibraryName` and `Runtime`'s two to `ElfLibraries`, as the sandbox's class loader
   reads the app's classes. Without the property, no class is rewritten.
3. `ElfLibraries` takes a host build on `java.library.path` first, then the APK's own library
   through the loader, then the JVM's own load, whose error the app gets.
4. On Linux, the platform's EGL, OpenGL ES, windows, native main loop (`ALooper`, `AChoreographer`,
   sensors, configuration) and audio come from the [bionic route](SIMULATOR_BIONIC.md)'s stand-ins
   for those libraries, which are host libraries: `prepare` puts them in `platform/`, `SoLoaderHost`
   loads them, and the loader asks them for functions by those names. The stand-ins for the C
   library, the log and bitmaps are left out, as the loader has its own.
5. The loader runs `JNI_OnLoad`, and registers each exported `Java_*` function with its class.

Before it loads a library, `ElfLibraries` checks its imports, and those of the libraries it needs,
against what the loader implements. One that needs more is refused: the app gets an
`UnsatisfiedLinkError` naming the functions, and the [error report](SIMULATOR_ERRORS.md) an entry
under `native library`. A library that native code opens with `dlopen` is checked the same way:
`dlopen` answers NULL, and `dlerror` gives the message. (Upstream binds such an import to a stub that logs and answers 0.)

What it does not do:

- **Media and camera from native code, and Vulkan:** `AMedia*`, `ACamera*` and `vk*` are refused, and
  so is OpenGL ES 1. On a Mac, `gl*`, `egl*`, `AAudio*`, OpenSL ES and `ANativeWindow_*` are too.
  Java's OpenGL ES is not affected.
- **React Native on a Mac, unless asked, and Flutter's engine:** there a React Native APK takes the
  loader only with `ANDROID_SIMULATOR_ELF_LOADER=on`. Flutter's Android engine is left out of it on
  both hosts; its plugins' libraries are not ([SIMULATOR_FLUTTER.md](SIMULATOR_FLUTTER.md)).
- **C++ exceptions through some libraries, on a Mac:** one built without its own unwinder
  (Reanimated) imports Android's `_Unwind_Resume`. It loads, but an exception passing through a
  function of its that has something to clean up ends the app, with a line in the log that says so.
- **JNA, on a Mac:** it opens libraries itself, so only its host builds load. On Linux the APK's own
  JNA runs in the loader, and opens the APK's libraries there (`ElfLoader.runsJna`): neither it nor
  a library opened through it takes a host build.
- **Calls the hook cannot see:** a library loaded by reflection, or through a method reference.
- **Libraries that call each other:** a library's imports are bound as it loads, after the libraries
  it needs. So one whose dependency calls back into it is refused, as are two that need each other.
  On Linux glibc takes both, with `ANDROID_SIMULATOR_ELF_LOADER=off`.
- **Loading on two threads at once:** upstream's `ElfLoader` holds one lock while `JNI_OnLoad` runs, so
  a `JNI_OnLoad` that waits for a thread which itself loads a library from Java hangs.
- **The device around it:** native code sees no system properties and always API level 37. Its own
  sockets are the host's, so `network offline` and proxies do not apply. `/proc`, `/system` and
  `/sdcard` are the host's.
- **Data sharing a page with code:** macOS has 16 KB pages, never writable and executable at once,
  so a library built for 4 KB pages can be refused with a message that says so.
  `--jvm-opt -Dapksim.moveSharedData=true` has the loader move the data instead.

What has been run:

| | Linux x86_64 | macOS arm64 |
| --- | --- | --- |
| `ElfLibrariesTest`: by-name and registered natives, varargs, stack arguments, threads, TLS, errno, files, refusals | passes | passes |
| Antimine 17.6.3: `libsgtatham` generates the board, `libgdx` | plays | plays, sounds on |
| MMKV 2.4.3: plain, encrypted and multi-process stores | works | works, and after a restart |

Antimine needs `ANDROID_SIMULATOR_DEX_TRANSLATOR=dex2jar`: on API 37 the default DEX translator fails
on one of its classes, with or without the loader.

The Mac was an M4 with macOS 26.5 and no `ffmpeg`. Antimine draws there on the ANGLE the distribution
carries (`lib-angle/`), and its Ogg sounds are decoded without `ffmpeg`
([playback](../SIMULATOR.md#audio-playback-files-and-codecs)). That was a build made on the Mac: a
downloaded release, which macOS quarantines, has not been tried.

The macOS build needs the macOS 14.4 SDK or later. The tests' Android libraries are checked in for both ABIs
(`simulator/host/src/test/elf-fixture`).

### Games and other apps on the loader

On Linux x86_64, compared with the bionic route on 2026-12-23,
at API 36, each to its first screen:

| App | Bionic route | Loader |
| --- | --- | --- |
| `samples/native-gl` and `samples/unity` (their `simulator_smoke.py` checks) | pass | pass |
| Antimine, KeePassDX, NewPipe, Breezy Weather, Fossify Gallery, Tasks.org, Material Files, Element X | drawn | the same picture |
| Shattered Pixel Dungeon, PPSSPP | drawn | drawn; the pictures move |
| Godot editor 3 | `libgodot_android.so` does not load | drawn |
| VLC | `libvlc.so` does not load, and it exits | drawn |
| Luanti | does not start: needs OpenGL ES 1 | does not start: needs OpenGL ES 1 |

What that took, in `host-natives/elfloader/linux.c` unless it says otherwise:

- **Signals a garbage collector stops threads with** (Unity's IL2CPP, Mono): upstream only remembers a
  handler. `SIGPWR`, `SIGXCPU`, the timers' and the real-time signals, which HotSpot has no use for,
  are now the host's: their handlers run, and `sigsuspend` waits. The JVM's own signals, and those
  that report a fault, stay as upstream has them.
- **The unwinder of Android's libc** (`_Unwind_*`), for a library built without its own. The host's
  does it, once told where each of the APK's libraries describes its frames.
- **`pthread_cleanup_push`**, `pthread_gettid_np`, `alarm`, `setitimer` and the quad-precision `frexpl` and `ldexpl`.
- **`ClassLoader.findLibrary`** (`SimulatorSandboxClassLoader`) answers for the APK's libraries:
  Unity's player asks it where `libil2cpp.so` is.
- **`java.io.FileDescriptor`'s `descriptor`**, which is `fd` on OpenJDK (`bionicloader.c`): Material
  Files' `libsyscall.so` reads it.

### React Native on the loader

On Linux x86_64 all of a React Native APK's libraries run in the loader, with
no host builds beside them. `SoLoaderHost` asks it for each library, and initializes the names
merged into one as the app asks for them: the loader's `FindClass` leaves a class uninitialized, as
ART's does, where HotSpot's own runs its `<clinit>`.

The apps of [App Integration](SIMULATOR_BIONIC.md#open-source-react-native-apps), each to the first
screen its scenario waits for, on Linux x86_64:

| App | Bionic route | Loader | Peak memory, bionic route | Peak memory, loader |
| --- | --- | --- | --- | --- |
| LNReader 2.1.5 | 8.9 s | 9.3 s | 694 MB | 712 MB |
| Joplin 3.7.14 | 7.2 s | 7.7 s | 750 MB | 750 MB |
| Mattermost 2.46.2 | 7.4 s | 7.9 s | 834 MB | 843 MB |
| Paperless Mobile 1.4.0 | 6.6 s | 6.1 s | 570 MB | 522 MB |
| Standard Notes 3.203.3 | 6.0 s | 6.5 s | 570 MB | 629 MB |
| Status (2025-10-24) | aborts at boot | 7.8 s | - | 755 MB |

Each time is the scenario's, from launch to that screen, and each number the median of three
launches with warm caches, run in turn, one at a time, on a 4-core VM. Launches of the
same app vary by up to a second and a half, more than the routes differ.

What it took besides apksim's loader as it is, all in `host-natives/elfloader` and `ElfLibraries`:

- **`AHardwareBuffer_*`** no longer has a library refused: `libNitroModules.so` imports it, and the
  loader's failing stubs do for an app that has no such buffer.
- **`_Unwind_Resume`**, which Reanimated imports to go on with a C++ exception after its own cleanup.
  The host's unwinder cannot take over from the APK's `libc++_shared.so`, whose own is hidden, so on
  x86_64 the loader has `libc++_shared.so` throw the same exception again from there.
- **Go's thread slot** (Status's `libgojni.so`): Go took bionic's `TLS_SLOT_APP`, `%fs:0x10`, where
  glibc keeps a pointer to the thread. It is told that `android_get_device_api_level` is missing,
  and then looks for a slot itself.
- **The log and `stderr`:** Go puts a pipe over file descriptor 2 and logs what it reads from it, so
  the loader's log went round until the pipe was full. The loader logs to a copy of the first one.

## The test app

[`samples/host-natives`](../../samples/host-natives) runs one check per served library (plus
Conscrypt) and logs `HostNatives: PASS|FAIL …`. Its first headless launch passed 5 of 7, which found
two bugs, both fixed in #6422:

- **graphics-path needed `GLIBC_2.43`.** The published build came from Ubuntu 26.04 runners, so it
  loaded on no older Linux; CI's verification ran on the same runners and never noticed. Linux
  builds now run in PyPA's `manylinux_2_28` image, and `build.sh` fails any library needing glibc
  newer than 2.28. The rebuild is `host-natives-graphics-path-1.0.1-r2`.
- **JNA's classes were never loaded.** Robolectric never acquires `com.sun.*`, so the sandbox handed
  `com.sun.jna` to its parent class loader, which has none of the APK's classes:
  `NoClassDefFoundError`. `SimulatorSandbox.AppLibraryConfiguration` makes an exception for
  `com.sun.jna.`.

With both, 7 of 7 pass.

## The graphics-path host build

This section records the one library built here.

### Why graphics-path, and only 1.0.1

- **The version Compose pins:** every stable Compose UI from 1.7.0-alpha08 through 1.12.1 pins
  `androidx.graphics:graphics-path:1.0.1`. Its `PathIteratorImpl` calls
  `System.loadLibrary("androidx.graphics.path")` unconditionally, so the simulator fails even at
  API 35.
- **The fixed version:** 1.1.0, which Compose UI 1.13.0-alpha02 and later and 1.13.0-beta02 pull
  in, loads the library only on Dalvik and falls back to Kotlin.
- **Why API 34+ is enough:** at API 34 and above, graphics-path walks paths with the framework
  `PathIterator`, which Robolectric 4.17's `ShadowNativePathIterator` supports. The library then
  only does `JNI_OnLoad` registration and conic-to-quadratic conversion. The code tied to Skia's
  `SkPathRef` layout (`PathIteratorPreApi34Impl`) is never reached.

### How it is built and released

- **The recipe.** [`host-natives/graphics-path/`](../../host-natives/graphics-path) pins AndroidX's
  sources by commit (`recipe.properties`) and checksum (`sources.sha256`), and compiles them
  unchanged with two stand-in headers: `host/android/api-level.h` (reports API 34) and a
  force-included `host_compat.h`. Linux gets static libstdc++ against glibc 2.28; macOS gets one
  universal arm64 + x86_64 dylib (macOS 11+). The build asserts that `JNI_OnLoad` is the only
  export.
- **The verification.** `host-natives/verify` is a standalone Robolectric build. At API 34, 35 and
  36 it checks three cases: 1.0.1 with the library matches the framework iterator's segments, 1.0.1
  without it throws `UnsatisfiedLinkError`, and 1.1.0 needs none.
- **The release line.** Releases follow the library's version, not this repository's:
  `host-natives-graphics-path-1.0.1`, then `-r2` for the glibc rebuild. `host-natives-<recipe>.yml` builds
  and verifies every recipe on each change and publishes only tags that don't exist yet. See
  [`RELEASING.md`](../RELEASING.md#the-host-natives-binaries).

### Gotchas met along the way

- **glibc floors.** A Linux library needs a glibc at least as new as every symbol version it links;
  built on `ubuntu-latest` it needed `sqrtf@GLIBC_2.43`. Build in `manylinux_2_28`. Debian 11
  doesn't work as a build image any more: its security archive is retired, and `apt-get` 404s.
- **Robolectric's never-acquired packages.** `com.sun.`, `java.`, `javax.`, `jdk.internal.` and
  `sun.` are always left to the parent class loader. An app library under one of them (JNA) needs an
  explicit exception in `SimulatorSandbox`.
- **Libraries Robolectric already has.** The simulator does not acquire `org.conscrypt` or
  `org.bouncycastle`, so their host builds are never used; check `SimulatorSandbox` before adding an
  index entry.
- **Bot-opened PRs.** The index PRs are opened with `GITHUB_TOKEN`, so GitHub holds their own
  `pull_request` runs for approval (`action_required`); the workflows dispatch the required checks
  instead. Auto-merge has not yet completed on such a PR.
- **Commit identity:** this repository's hooks and its `No Agent Attribution` gate reject an agent
  git identity. Cloud sandboxes often set one globally; commit as the human who owns the work.
- **Formatting the verify build:** `host-natives/verify` is outside the root build, so
  `ktfmtCheckAll` doesn't format it. Run the ktfmt CLI with `--google-style`.
- **actionlint:** it flags the `macos-15-intel` runner label because its built-in list is stale.
  GitHub accepts the label.

## The rive-android host build

Rive's Android runtime is C++ behind JNI: the `.riv` file, artboards, state machines, data binding,
text (HarfBuzz) and scripting (Luau) all live in `librive-android`. It has two renderers. The Rive
renderer draws with OpenGL ES or Vulkan into the view's surface; the Canvas renderer calls back into
`android.graphics.Path`, `Paint` and `Canvas`, and draws with `Surface.lockCanvas`. Rive falls back
to Canvas wherever its GPU renderer does not start, emulators included.

- **The library.** [`host-natives/rive/`](../../host-natives/rive) builds rive-android's
  `kotlin/src/main/cpp` and the rive-runtime it pins, with Rive's own premake flow and the options
  rive-android's CMake passes it, into one host library. Its sources are unchanged except for
  `host/host.patch` (OpenJDK's `<jni.h>` signatures at two call sites, `RiveAnimationView` kept on
  Canvas, and the render contexts' host hooks) and a rewrite of `->FindClass(` to the runtime's own ClassLoader-based
  lookup, as Rive's worker threads see only the boot class path and the framework's classes live in
  the sandbox. The NDK pieces it calls (logging, `AndroidBitmap_*`, the API level, native windows)
  are written in `host/HostAndroid.cpp` over the device's Java API; `AndroidBitmap_lockPixels`
  hands out RGBA bytes, converted through colour ints, since a bitmap's memory is in the host's byte
  order under Robolectric's native graphics. GL and EGL go through glad and Vulkan through its
  loader, all resolved at run time, so the library needs only glibc. Its exported JNI surface is the Android library's, symbol for symbol (310 at 11.17.0).
- **stdout.** On a device stdout goes nowhere, so the runtime prints there (Luau's `print`, Yoga's
  logger); in the simulator stdout is the control channel. `printf`, `puts`, `putchar`, `vprintf`
  and `stdout` are linked with `--wrap` to stderr on Linux; on macOS, whose linker has no `--wrap`,
  `llvm-objcopy --redefine-sym` renames them in every object. `build.sh` checks none is left.
- **macOS.** One universal library: the runtime and the JNI layer are built once per architecture
  (arm64, x86_64) and joined with `lipo`. Rive's Metal and Objective-C sources are left out
  (`--nop-obj-c`; Metal is a GPU backend the host build never starts), and so is the renderer's
  Metal shader library, which would otherwise need Xcode's Metal toolchain.
- **The TextureView.** `RiveAnimationView` is a `TextureView`, and Robolectric gives one no texture
  (`ShadowTextureView`), and a `Surface` made from a `SurfaceTexture` no native surface. The
  simulator's `SimulatorShadowTextureView` makes the texture at the view's first draw, as the
  framework's `getTextureLayer` does, and `SimulatorShadowSurface` gives a surface made from it a
  `lockCanvas` over a bitmap, which `unlockCanvasAndPost` hands to the view to draw. Any app that
  draws a `TextureView` with a canvas benefits, not only Rive.
- **The GPU renderer (Compose API).** `app.rive.Rive` renders only with the Rive renderer, on an
  EGL context the app makes through `android.opengl.EGL14` over the `TextureView`'s
  `SurfaceTexture`. The simulator's `SimulatorShadowEGL14` answers those calls with tagged tokens
  and remembers each window surface's `Surface`. The host build's EGL calls go to
  `host/HostEgl.cpp` (redirected in its stand-in `EGL/egl.h`), which loads the host's EGL (Mesa's
  surfaceless platform where there is one; on macOS, the `libEGL.dylib` beside the library: ANGLE
  over Metal, the same build as Filament's, shipped as the archive's `files`), gives each token a real ES 3 context and an offscreen
  pbuffer at the window's size, and on `eglSwapBuffers` reads the frame back and hands it to
  `SimulatorShadowEGL14.present`, which draws it into the `Surface` and so the view. Mesa's
  llvmpipe is enough: Rive draws in its MSAA mode, as on a GPU without pixel-local storage. Where
  the host has no EGL, `RenderContextGL` throws `RiveRenderException`, as on a device without
  OpenGL ES, so `rememberRiveWorkerOrNull` returns null instead of the simulator crashing;
  `RenderContextVulkan` always does.
- **Verification.** `host-natives-rive.yml`'s `verify-rive` jobs (Linux, and macOS on arm64) add the
  fresh build to a local index and run [`samples/rive`](../../samples/rive) in the simulator
  (`simulator_smoke.py --check rive`): vector animation, embedded images and an embedded font on
  Canvas, each checked for a drawn frame, with a screenshot kept. The same embedded-image file also
  draws through the Compose API on the GPU renderer, and both jobs require its worker to start
  (`--expect "PASS compose: a GPU worker started"`): on Mesa's llvmpipe on Linux, on ANGLE over
  Metal on macOS.
- **Not covered.**
  - `RiveAnimationView` on the GPU renderer: it stays on Canvas, which is cheaper and needs no EGL.
  - System fallback fonts. Rive finds them by parsing `/system/etc/fonts.xml` and reading
    `/system/fonts`, which a host doesn't have, so text that needs glyphs its `.riv` doesn't embed
    is unverified.
  - Audio: miniaudio loads the host's audio backend at run time; not exercised.

## The matrix-sdk-ffi host build

Element X is the Matrix Rust SDK behind UniFFI: `libmatrix_sdk_ffi` holds the client, its crypto,
its stores (SQLite) and its HTTP stack (rustls over aws-lc). The app's `Application.onCreate`
first calls its own `org.matrix.rustsdk.Android.init(context)`, a JNI function the library exports
for rustls-platform-verifier, and from then on calls the library through the UniFFI Kotlin
bindings, which load it with JNA.

- **The library.** [`host-natives/matrix-sdk-ffi/`](../../host-natives/matrix-sdk-ffi) builds
  `bindings/matrix-sdk-ffi` for `x86_64-unknown-linux-gnu` at the matrix-rust-sdk commit the
  sdk-android release was built from (matrix-rust-components-kotlin's `sdk-v<version>` tag names
  it), with the same `cargo rustc --crate-type cdylib`, Kotlin features and
  `small-release-stripped` profile as `cargo xtask kotlin build-android-library`. The sources are
  unchanged but for one added module: a no-op `Java_org_matrix_rustsdk_Android_init`, which the
  Android build has from its Android-only `android_platform.rs`. Off Android the SDK verifies TLS
  with its own roots, logs to stderr, and links only glibc.
- **Exactly one release per build.** UniFFI checks its contract version and every function's
  checksum against the library when each component initializes, so a build from another commit,
  or with other features, fails at first use. The index library is `buildIdOnly`: a build serves
  only an APK whose `libmatrix_sdk_ffi.so` has one of the Android build IDs of the release it was
  made for, and `index.py watch` asks for a recipe bump for each new release instead of reusing a
  build.
- **Loading.** `System.loadLibrary` finds the build on `java.library.path`; JNA does not read that,
  so the index sets `jna.library.path` to the build's directory (a `*.library.path` property joins
  every library's directory, for APKs with several UniFFI libraries).
- **Verification.** `host-natives-matrix-sdk-ffi.yml`'s `verify-matrix-sdk-ffi` job runs
  `host-natives/verify`'s `MatrixSdkFfiTest` in Robolectric against the release's own bindings:
  `Android.init`, every UniFFI component's checksums, the commit the library reports, and calls
  into Rust.
- **Element X.** With this build and [SQLCipher's](#the-sqlcipher-host-build), Element X starts in
  the simulator to its onboarding screen. Its startup also binds Element Classic's service (another
  app, to offer migrating its session); the simulator now fails a bind nothing on the device serves,
  as a device does, rather than Robolectric's `onServiceConnected(null, null)`.
- **Not covered.** Element X's other native libraries are not loaded at startup and have no host
  build: `libmatrix_rtc_ffi` (calls), `libuniffi_wysiwyg_composer` (the rich text editor),
  `libmaplibre`, `libzxingcpp_android`, `libopuscodec`.

## The sqlcipher host build

[`host-natives/sqlcipher/`](../../host-natives/sqlcipher) builds `libsqlcipher` from
sqlcipher-android's sources at the release's tag, as its `ndk-build` does: the SQLCipher
amalgamation, generated from its `sqlcipher` submodule (which needs Tcl), with the `Android.mk`'s
flags, over libtomcrypt (the published AAR's provider, so no OpenSSL), and the JNI layer, AOSP's
`android.database.sqlite` bindings, which registers its natives in `JNI_OnLoad`. The sources are
unchanged; only `<android/log.h>` is a host stand-in, logging to stderr. The library exports only
`JNI_OnLoad` and binds its own SQLite (`-Bsymbolic`), as the JVM can have another SQLite loaded. A
later release reuses the build through `index.py watch` only where its native API is unchanged.
`host-natives-sqlcipher.yml`'s `verify-sqlcipher` job writes an encrypted database through the
release's own classes in Robolectric, reads it back, and checks a wrong key is refused.

## Strategy C candidates beyond graphics-path

| Library | Why it might work | Why it might not |
| --- | --- | --- |
| MMKV ([#6420](https://github.com/yschimke/compose-ai-tools/issues/6420)) | Hard failure at startup in apps that use it; open-source C++ with a POSIX core | The JNI layer may use Android-only APIs (ashmem, `android/log`); not inspected |
| DataStore shared counter | About four POSIX calls; sqlite-bundled is an AndroidX precedent for host targets | Not needed while the Kotlin fallback survives R8; better upstreamed into AndroidX |

Each needs the same discipline as graphics-path: a recipe beside `host-natives/graphics-path/`, with
sources pinned by commit and checksum, a verification suite that fails without the library, and an
index entry whose `release.recipe` names it.

## GPU and engine apps

A host library loads, but these apps then need something the simulator does not have.

- **Surfaces and GL.** Robolectric only shapes the API: `ShadowSurfaceView`'s holder returns `null`
  from `getSurface()` and `lockCanvas()`, `ShadowTextureView` returns a stub texture layer (the
  simulator now gives a `TextureView` a texture a canvas can draw into; see
  [Rive](#the-rive-android-host-build)),
  `ShadowGLSurfaceView` starts no GL thread, and there is no EGL or GLES. The simulator now gives a
  `SurfaceView` a real surface (`SimulatorShadowSurfaceView`): an `ImageReader` behind
  `getSurface()`, read back once per frame it posts, and composited under or over its window.
  Java's own OpenGL ES (`GLSurfaceView`, libGDX) draws on the host's through LWJGL (`HostGl`):
  `EGL10` (`SimulatorShadowEGLImpl`) backs each OpenGL ES 2 or 3 context with a real one on the
  host's EGL (Mesa's surfaceless platform; the system's `libEGL` when the first one found has no
  driver, as a Nix JDK's glvnd), and each surface it is made current with a pbuffer at the
  surface's size. `SimulatorShadowGLES20` and `SimulatorShadowGLES30`, generated from
  `android.jar` and LWJGL's signatures by
  [`simulator/core/gl/generate_gles_shadows.py`](../../simulator/core/gl/generate_gles_shadows.py)
  (as AOSP's `glgen` generates the framework's JNI), forward every call made on a thread with a
  host context current, arrays and heap buffers copied through native memory (`GlMemory`), and the
  string and mapped-buffer ones by hand (`HostGles`); elsewhere they answer as before, with no GPU
  (`NoGpuGles`). `eglSwapBuffers` reads the frame back (BGRA where the driver reads it, so with no
  swizzle) and posts it to the `SurfaceView`'s holder as one of its frames. Not yet: `EGL14` from
  Java (tokens for Rive's host build, no context), sharing a context with an APK's own native
  OpenGL ES. On macOS the host EGL is ANGLE, in the distribution's `lib-angle/`.
  Filament renders into that surface through [`host-natives/filament`](../../host-natives/filament)
  ([#6428](https://github.com/yschimke/compose-ai-tools/issues/6428)): `filament-jni` built from
  Filament's sources with the OpenGL backend on headless EGL (Mesa's software drivers, or the host
  GPU's). `Engine.createSwapChain(surface)` gets a readable headless swap chain at the surface's size;
  each frame is read back as it ends and drawn onto the `Surface` with `lockHardwareCanvas()`, so it
  reaches the screen the way any `SurfaceView` frame does. An sRGB swap chain
  (`CONFIG_SRGB_COLORSPACE`, which apps ask for at feature level 0) gets a linear pbuffer, since Mesa
  refuses an sRGB one, and the read-back frame is sRGB-encoded instead. The GPU (or llvmpipe) renders; the one
  readback per frame is the cost. On macOS, which has no OpenGL ES (and an Android app's materials
  are OpenGL ES only, the shader model being fixed when Filament is built), the same layer runs on
  ANGLE, OpenGL ES over Metal: built from source at the commit `host-natives/angle/angle.properties`
  pins, once, by `angle.yml`, which publishes it as a release the macOS builds download
  (`host-natives/angle/fetch.sh`; they build it themselves only before that is out), and shipped beside the
  library as the index entry's `files` (`libEGL.dylib`, `libGLESv2.dylib`), which a CLI extracts
  into the same directory.
- **Unity.** The game's own code is machine code (`libil2cpp.so`); no host build can stand in for
  it. An APK built for x86-64 runs its own libraries on Linux x86_64 instead
  ([`SIMULATOR_UNITY.md`](SIMULATOR_UNITY.md)).
- **Godot.** Nobody publishes a desktop `libgodot_android.so`: its JNI layer depends on Android
  window, EGL, asset and audio APIs. [LibGodot](https://github.com/migeran/libgodot) builds the
  engine as a desktop shared library, but drives it through GDExtension, not the `GodotLib` JNI the
  APK's Java calls. A GDScript-only game's `.pck` could run in a desktop Godot of the same version,
  beside the simulator rather than in it.

## Open questions

- **Libraries without a build ID.** Most do carry one (Ink, JNA, Conscrypt, libsignal); sqlite-bundled
  and zstd-jni do not, and match by version marker and file name instead. A third-party library with
  neither falls back to the newest build. A hash of the APK's `.so` would name it, if packaging
  leaves the file byte-identical.
- **R8 and fallbacks.** Whether DataStore's Kotlin fallback survives minification. If it doesn't,
  minified APKs that use multi-process DataStore fail at their first counter use.
- **Fresco's default pipeline.** Whether it needs `imagepipeline-native` when nothing configures
  native code.

## How this was measured

- **Artifacts:** each artifact's archive index was read over HTTP range requests from
  `dl.google.com/dl/android/maven2` and `repo1.maven.org/maven2`, at the newest stable version in
  `maven-metadata.xml` unless a version is given. Native libraries were listed by extension (`.so`,
  `.dylib`, `.dll`, `.jnilib`) and directory.
- **Load sites:** found with `javap -c -p` over `classes.jar`, for methods that call
  `System.loadLibrary`, `System.load` or `Runtime.loadLibrary`.
  - "Handler" means an exception-table entry in that method for `UnsatisfiedLinkError`,
    `LinkageError`, `Error` or `Throwable`. For Sentry, Bugsnag, Datadog and Conscrypt, the callers
    were checked as well.
  - "Not checked" means the load wasn't a direct call in the artifact's own classes.
- **The AndroidX list:** taken from all 165 groups in Google Maven's index, at the latest version
  of each artifact.

All of it is a snapshot. Re-check the version and the load site before acting on a row.
