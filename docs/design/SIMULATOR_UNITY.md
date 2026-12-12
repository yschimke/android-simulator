# Unity apps in the simulator (Linux x86_64)

**Status: groundwork, 2026-12-10.** The simulator runs a native renderer the way Unity's player
does, on Linux x86_64, from the APK's own x86_64 libraries. `samples/native-gl` checks this in CI.
No real Unity APK has been run yet: this session had none with x86_64 libraries, and could not
fetch one. [What is untested](#untested-with-a-real-unity-apk) lists the parts that only a real
player will show.

`SIMULATOR_NATIVE_LIBRARIES.md` put Unity out of scope because "the game's own code is ARM machine
code". That is true of most store builds, but Unity also builds for x86-64 (Player Settings, Target
Architectures). Its x86_64 `libunity.so`, `libil2cpp.so` and `libmain.so` are x86_64 ELF shared
objects, like React Native's. The [bionic route](SIMULATOR_BIONIC.md) already loads those on
glibc. What Unity needed beyond that was a renderer: native OpenGL ES drawing into an
`ANativeWindow`, from a thread of its own.

![samples/native-gl after a tap: a red triangle on blue, drawn by the engine's own thread through ANativeWindow and EGL on llvmpipe](evidence/simulator-unity/native-gl-tapped.png)

## How Unity's player starts

These are the steps of Unity's Android player, and which part of the simulator serves each one:

1. **`UnityPlayerActivity`** (or Unity 6's default, **GameActivity**) creates a `SurfaceView`.
   `System.loadLibrary("main")` loads `libmain.so`. `NativeLoader.load(nativeLibraryDir)` then
   opens `libunity.so` **by its full path** in `ApplicationInfo.nativeLibraryDir` and runs its
   `JNI_OnLoad`, which registers the player's native methods.
   - *Simulator:* on the bionic route, `nativeLibraryDir` holds links to the readied libraries
     (`SoLoaderHost.linkBionicLibraries`), as a device's holds the extracted ones. glibc's
     `dlopen` sees that the path is the file it has already loaded and returns it.
2. **The player reads its data** (`assets/bin/Data/…`, `global-metadata.dat`) out of the APK file.
   It finds the file at `getPackageCodePath()`, and some versions go through `AAssetManager`.
   - *Simulator:* `getPackageCodePath()` is the APK given on the command line. `AAssetManager`
     can now also seek, give a file descriptor (an anonymous file holding the asset) and list a
     directory.
3. **It checks the device's OpenGL ES version**, through `ActivityManager.getDeviceConfigurationInfo()`.
   - *Simulator:* Robolectric reported 0, which reads as "no OpenGL ES". It now reports 3.2
     (`SimulatorShadowActivityManager`).
4. **When the surface changes**, the player makes an `ANativeWindow` of it, and its render thread
   creates an EGL window surface on it. It tries Vulkan first if the build lists it, through
   `dlopen("libvulkan.so")`. That fails here, so it uses OpenGL ES.
   - *Simulator:* the stand-in `libandroid.so` makes a real `ANativeWindow` over the Java
     `Surface` (`nativewindow.c`). The stand-in `libEGL.so` (`egl.c`) is Android's EGL over the
     simulator's one host EGL: `HostGl`'s display (Mesa's surfaceless one; llvmpipe draws when
     there is no GPU), the same that Java's OpenGL ES uses. A window surface is a pbuffer at the
     window's size. `eglSwapBuffers` hands each frame to `NativeWindows.swap`, which paces it to 60
     frames a second, reads it back and posts it to the `SurfaceView` (`WindowFrames`), as for
     every OpenGL ES frame ([`SIMULATOR_OPENGL.md`](SIMULATOR_OPENGL.md)).
     `libGLESv2.so` and `libGLESv3.so` need the host's `libGLESv2.so.2`.
5. **Input and lifecycle** go through JNI calls from the Java side. GameActivity also sends work
   to the main thread through a pipe on the main thread's `ALooper`.
   - *Simulator:* touches reach native code unchanged. The main thread's `ALooper` is real now:
     a native thread waits on its file descriptors, and the main `Looper` runs their callbacks
     (`NativeLoopers`).
6. **Audio:** FMOD's OpenSL ES output, or AAudio, which FMOD and Wwise load with `dlopen`. Wwise
   sizes its stream from `AudioManager`'s `PROPERTY_OUTPUT_SAMPLE_RATE` and
   `PROPERTY_OUTPUT_FRAMES_PER_BUFFER` first.
   - *Simulator:* the stand-in `libOpenSLES.so` answers `SL_RESULT_FEATURE_UNSUPPORTED`. The
     stand-in `libaaudio.so` opens output streams with no device behind them that still play in
     real time, and `AudioManager` answers those two properties (48000 Hz, 192 frames) where
     Robolectric left them null. The game is silent, but its mixer keeps time.

Each step has a counterpart in `samples/native-gl`. Its loader library opens the engine from
`nativeLibraryDir` and runs the engine's `JNI_OnLoad`. The engine registers its methods there, adds
a pipe to the main thread's `ALooper`, probes OpenSL ES and plays half a second through AAudio.
Its render thread draws OpenGL ES 3 through `ANativeWindow` and EGL. `simulator_smoke.py --check
native-gl` checks four things: that frame, that a tap reaches the engine, that the engine's message
reaches the main thread through the looper, and that the audio output's properties are answered
and an AAudio stream keeps time. CI runs the check.

## Building a Unity app for the simulator

- **Target architectures:** add x86-64 (Player Settings → Other Settings → Target Architectures).
  An APK with only ARM libraries is still a blocker (`--blockers` says so).
- **Scripting backend:** IL2CPP. This is required for x86-64 on Android.
- **Graphics APIs:** OpenGL ES 3 works. Vulkan has no driver here: the player falls back to
  OpenGL ES if it is listed, so list it.
- **Host:** Linux x86_64 with Mesa's EGL and OpenGL ES (`libegl1 libegl-mesa0 libgles2` on
  Ubuntu).

## A real Unity APK: Alto's Odyssey

A store game that ships x86-64, Alto's Odyssey (Unity 2021.3, IL2CPP, `UnityPlayerActivity`,
with Wwise audio), now starts in the simulator. It runs its C# scripts (GDPR, purchases and Play
Games sign-in, all of which fail offline) and draws animated frames, though the screen it reaches
is still dark, waiting at its GDPR consent prompt. Getting there took these fixes, each a gap a
real player meets that `samples/native-gl` did not:

- **More of bionic's ABI in the stand-in `libc.so`.** bionic's `sem_t` is 16 bytes, glibc's 32,
  so semaphores are the stand-in's own, on a futex. `sigsetjmp` is a function in bionic and a
  macro in glibc. `__cxa_guard_*` (which bionic's `libstdc++.so` exports, so it joins the libraries
  whose imports are versioned onto the stand-in), `__pthread_cleanup_push`/`pop`, `__umask_chk`,
  `__system_property_read`/`set`, and in `liblog`, `__android_log_buf_write`.
- **A real `AChoreographer`.** Android Frame Pacing (Swappy, in Unity's player) waits, as it
  starts, for its looper thread to have one: per thread, a `timerfd` on the thread's `ALooper`
  firing frame callbacks on a 60 Hz grid.
- **A native thread's `FindClass`.** Wwise looks up `android.content.Context` on a thread it
  attached itself. HotSpot answers that from the system class path, whose classes are not the
  sandbox's, and the call that follows crashed the JVM ("wrong object class"). The bionic
  `libandroid.so` swaps the JNI `FindClass` (JVMTI's `SetJNIFunctionTable`) for one that, on a
  thread with no Java frames, asks the sandbox's loader first.
- **A `Choreographer` off the main thread.** Unity paces its main loop by Java's `Choreographer` on
  a thread of its own ("UnityChoreographer"). Robolectric's display-event receivers share one
  "next vsync", which the main thread's always took, so that one never had a frame and the player
  waited forever after its first frames. `SimulatorShadowDisplayEventReceiver` gives a receiver on
  any other looper vsyncs of its own, on its looper at the simulator's frame delay.
- **Unity 6.0's later players (6000.0.85f2).** Their `libunity.so` lists `libmediandk.so` as a
  dependency, though it imports nothing from it, so the stand-ins include an empty one. Their
  GameActivity (the Game Development Kit's 4.4) finds `libmain.so` with
  `((BaseDexClassLoader) getClassLoader()).findLibrary("main")`; the converter rewrites that cast
  to `AppClassLoaders.asBaseDex`, whose stand-in loader looks in the app's `nativeLibraryDir`.

Still untested: GameActivity's `InputEnabledSurfaceView` and GameTextInput (Alto's uses
`UnityPlayerActivity`), and speed (llvmpipe on a CPU, every frame read back). The
[Unity Sample](../../.github/workflows/unity-sample.yml) workflow's `apkpure-packages` input fetches
store games' x86-64 builds on the runner to try others.

## `samples/unity`: a real Unity player

`samples/unity` is a Unity 6 project with one script and a build method, and no scene or asset of
its own. `UnitySample.cs` makes two cameras when the scene loads, and their clears are the picture:
a red square on green. A tap turns the green blue. `SimulatorBuild.Build` writes an APK with the
settings [above](#building-a-unity-app-for-the-simulator): IL2CPP, ARM64 and x86-64, OpenGL ES 3
alone, and GameActivity (or `-sampleEntry Activity` for `UnityPlayerActivity`).

The [Unity Sample](../../.github/workflows/unity-sample.yml) workflow builds it with game-ci's
`unity-builder` and runs it with `simulator_smoke.py --check unity`, which waits for
`UnitySample: PASS 60 frames`, checks the screenshot's colours, taps and checks again. It runs only
by hand (Actions → Unity Sample → Run workflow), not on pull requests. By default it runs the
sample's APK from a GitHub release (the workflow's `SAMPLE_APK_URL`, checked against
`SAMPLE_APK_SHA256`), built once locally, so it needs no Unity licence. When `samples/unity` or its
Unity version changes, build it again locally (below), attach it to a new release
(`gh release create unity-sample-<unity version> unity-sample.apk --prerelease`) and update both
values. `source: build` builds it in CI instead, which takes a Unity licence (`UNITY_EMAIL`,
`UNITY_PASSWORD`, and `UNITY_LICENSE` or `UNITY_SERIAL` as repository secrets; an account that signs
in with Google, Apple or 2FA cannot log in from batch mode) and most of an hour. Its `apk-urls` input
skips the sample and tries Unity APKs
someone else built: it lists each one's ABIs in the run's summary and runs the first with an
x86_64 `libunity.so` (`--check launch`: still running a minute later, a screenshot, and the log's
`Unity` lines). Its artifacts are the APK (`unity-sample-apk`) and the simulator's screenshots and
log (`unity-sample-simulator`). To build it locally, open `samples/unity` in Unity 6 with Android
Build Support, or run the editor with
`-batchmode -quit -projectPath samples/unity -buildTarget Android -executeMethod SimulatorBuild.Build
-customBuildPath <apk> -sampleEntry GameActivity`.

## Not done

- **Other hosts.** macOS and arm64 Linux would need host builds of Unity's player, which Unity
  does not publish.
- **Vulkan.**
- **Audio output.** A real OpenSL ES or AAudio sink would let a game be heard. Mixing happens
  either way.
- **`NativeActivity`.** Its Java side calls `android_runtime`'s native methods, which Robolectric
  does not have. GameActivity carries its own native glue, and that glue works.
