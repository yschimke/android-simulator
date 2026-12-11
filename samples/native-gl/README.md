# Native OpenGL ES app (Unity-shaped)

A native renderer laid out like a game engine's Android player (Unity's), with no engine behind it:

- `libnativeglmain.so`, the loader (what `libmain.so` is to `libunity.so`), opens
  `libnativegl.so` from `ApplicationInfo.nativeLibraryDir` by its full path and runs its
  `JNI_OnLoad`, which registers `Renderer`'s methods.
- The engine makes an `ANativeWindow` of the `SurfaceView`'s surface and draws OpenGL ES 3 through
  EGL on a thread of its own: a red triangle on green, or on blue after a tap.
- After ten frames it logs `NativeGlSample: PASS 10 frames …`. It then writes to a pipe on the
  main thread's `ALooper`, as GameActivity (Unity 6's default) does, and the main thread logs
  `NativeGlSample: PASS main looper …`.
- At startup it asks OpenSL ES for an engine, as a game's mixer does, and goes on silent without
  one. It reads `AudioManager`'s output sample rate and frames per buffer, as Wwise does, and logs
  `NativeGlSample: PASS audio output …`. It then opens `libaaudio.so` with `dlopen` and
  `RTLD_LOCAL` alone, as Wwise does, plays half a second of silence through a callback stream, and
  logs `NativeGlSample: PASS audio: AAudio played …` when the callback kept up with the stream's
  rate.

The simulator runs its x86_64 libraries on the bionic route (Linux x86_64) and draws on the host's
OpenGL ES (Mesa's; llvmpipe without a GPU): [`SIMULATOR_UNITY.md`](../../docs/design/SIMULATOR_UNITY.md).

```sh
sudo apt-get install -y libegl1 libegl-mesa0 libgles2 libgl1-mesa-dri   # Ubuntu, if missing
./gradlew :simulator-cli:installDist -Pandroid-simulator.bionic=true :samples:native-gl:assembleDebug
python3 .github/scripts/simulator_smoke.py \
  --cli simulator/cli/build/install/android-simulator/bin/android-simulator \
  --apk samples/native-gl/build/outputs/apk/debug/native-gl-debug.apk \
  --check native-gl --sdk 36 --java <JDK 21 home>
```

The build needs the Android Gradle plugin's default NDK. The check takes two screenshots
(`build/simulator-smoke/native-gl.png`, `native-gl-tapped.png`), before and after a tap, and needs
both colours in each. CI runs it after `samples/gl`'s check.
