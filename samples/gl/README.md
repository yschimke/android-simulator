# OpenGL ES app

One activity with a `GLSurfaceView` on OpenGL ES 2: it clears to blue, draws a yellow triangle
with a shader program, and shows the `GL_RENDERER` it got. After ten frames with no GL error it
logs `GlSample: PASS 10 frames drawn`.

In the simulator it draws on the host's OpenGL ES (`HostGl`: Mesa's EGL on Linux, llvmpipe where
there is no GPU), so the renderer reads `llvmpipe (LLVM …)`; with no host EGL, or
`ANDROID_SIMULATOR_GL=off`, it reads `android-simulator (no GPU)` and the view stays black.

```sh
sudo apt-get install -y libegl1 libegl-mesa0 libgles2 libgl1-mesa-dri   # Ubuntu, if missing
./gradlew :simulator-cli:installDist :samples:gl:assembleDebug
python3 .github/scripts/simulator_smoke.py \
  --cli simulator/cli/build/install/android-simulator/bin/android-simulator \
  --apk samples/gl/build/outputs/apk/debug/gl-debug.apk \
  --check gl --sdk 36 --java <JDK 21 home> --expect llvmpipe
```

The check takes a screenshot (`build/simulator-smoke/gl.png`) and requires both colours in it. CI
runs it after the unit tests.
