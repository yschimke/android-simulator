# OpenGL ES in the simulator: one host EGL, one way to the screen

An app reaches OpenGL ES in four ways. All four draw with the host's own OpenGL ES: Mesa on Linux,
where llvmpipe draws when there is no GPU, and on Apple silicon Macs ANGLE over Metal, which the
distribution carries (`lib-angle/`, the release of `host-natives/angle` that the version catalog
pins). Each needs an EGL front end in the shape the app calls.
Two parts are shared and are not written again for each front end:

- **`HostGl`** (`simulator/core/.../gl/HostGl.java`) is the one host EGL. It loads `libEGL` through
  LWJGL and finds a headless display: Mesa's surfaceless platform where there is one, else the
  default display, else the system's `libEGL.so.1`. It also chooses the configs, makes contexts and
  pbuffers, and reads a frame back with `readFrame`. That function saves and restores whatever
  framebuffer, pack buffer or pack state the app left set. `ANDROID_SIMULATOR_GL=off` (or `none`)
  turns it off for every front end at once.
- **`WindowFrames`** (`simulator/core/.../gl/WindowFrames.java`) is the one way to the screen:
  - It gives a window surface's size (the surface view's, or else the display's).
  - It paces swaps to 60 frames a second.
  - It reads the current frame back (`Readback`, through `HostGl.readFrame`) and posts it. A
    `SurfaceView` takes the frame as its front buffer. Any other `Surface`, such as a
    `TextureView`'s, gets it drawn on a hardware canvas.

| Front end | Who calls it | What it adds |
| --- | --- | --- |
| `SimulatorShadowEGLImpl` (Java `EGL10`) | `GLSurfaceView`, libGDX | The configs and handles `EGL10` hands out. A host context and pbuffer behind each of its own. |
| `host-natives/bionic/egl.c` (native `libEGL.so`) | An APK's own x86_64 libraries on the [bionic route](SIMULATOR_BIONIC.md): Unity's player, `samples/native-gl` | Android's EGL ABI, forwarded to `HostGl`'s library and display. A window surface is a pbuffer that is replaced when the window resizes. `eglSwapBuffers` calls `NativeWindows.swap`. |
| `SimulatorShadowEGL14` (Java `EGL14`) | Rive's Compose API, through the prebuilt Rive host library | Tagged tokens with no GPU behind them. The prebuilt `host-natives/rive/host/HostEgl.cpp` maps them to real host EGL objects, and `present` posts its frames through `WindowFrames.postRgba`. |
| `host-natives/filament/host/HostSurface.cpp` | Filament | Filament's own headless swap chain. It posts through `Surface.lockHardwareCanvas`. |

`egl.c` has no host EGL of its own. When it is first used, it asks the simulator's sandbox (through
the stand-in `libandroid.so`, in `nativewindow.c`) for `HostGl.display()` and `HostGl.library()`.
It then opens that same `libEGL` and forwards calls to it. Native calls and LWJGL's therefore reach
one EGL, one display and one thread's current context. A native swap reaches Java in
`NativeWindows.swap`. That method takes the context native code made current
(`HostGl.adoptCurrent` loads LWJGL's OpenGL ES entry points for it on that thread). It then reads
the frame back and posts it as `GLSurfaceView`'s frames are posted. A buffer an app draws itself
with `ANativeWindow_lock` is posted through `NativeWindows.post` and `WindowFrames.postRgba`.

## The two host libraries that are binaries

The Rive and Filament host libraries are published, prebuilt, through the host-natives index.
They cannot change as the simulator's Java changes, so each keeps a contract:

- **Rive** calls `SimulatorShadowEGL14.present(long, ByteBuffer, int, int)` and
  `takeReleased()`, and relies on the token layout (`0x51D0` in the top 16 bits, the kind in bits
  32 to 47). `HostEgl.cpp` keeps its own host-EGL loader (glad), readback and flip.
- **Filament** keeps its own headless EGL and readback, and posts through the public `Surface`
  API.

When either library is next rebuilt, it can drop its own host-EGL code. It can take `HostGl`'s
display and library and post through `WindowFrames`, as `egl.c` does now. Until then, the Java
side of each contract stays as it is.
