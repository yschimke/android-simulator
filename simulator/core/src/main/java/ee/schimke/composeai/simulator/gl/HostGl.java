package ee.schimke.composeai.simulator.gl;

import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Locale;
import org.lwjgl.PointerBuffer;
import org.lwjgl.egl.EGL;
import org.lwjgl.egl.EGL10;
import org.lwjgl.egl.EGL12;
import org.lwjgl.egl.EGL14;
import org.lwjgl.opengles.GLES;
import org.lwjgl.opengles.GLES20;
import org.lwjgl.opengles.GLES30;
import org.lwjgl.opengles.GLESCapabilities;
import org.lwjgl.system.Configuration;
import org.lwjgl.system.JNI;
import org.lwjgl.system.MemoryStack;
import org.lwjgl.system.SharedLibrary;

/**
 * OpenGL ES on the host's own EGL, for the app's Java OpenGL ES: {@code EGL10} ({@code
 * GLSurfaceView}, libGDX) gives each OpenGL ES 2 or 3 context it makes a real one here, and each
 * window or pbuffer surface an offscreen (pbuffer) surface at its size; {@code GLES20} and {@code
 * GLES30} calls on a thread with one current go to the host's OpenGL ES ({@code
 * SimulatorShadowGLES20}); and a swap reads the frame back for the window ({@link #readFrame}).
 *
 * <p>The host's EGL is Mesa's on Linux (its surfaceless platform, so no display server is needed;
 * llvmpipe draws where there is no GPU), or whatever {@code libEGL} and {@code libGLESv2} LWJGL
 * finds ({@code -Dorg.lwjgl.egl.libname}, {@code -Dorg.lwjgl.opengles.libname}). Where there is
 * none (macOS without ANGLE on the library path, a host without Mesa's EGL), or with {@code
 * ANDROID_SIMULATOR_GL=off}, {@link #available} is false and the simulator answers OpenGL ES with
 * no GPU, as before ({@link NoGpuGles}).
 *
 * <p>Handles here are the host's: {@code EGLDisplay}, {@code EGLConfig}, {@code EGLContext} and
 * {@code EGLSurface} pointers.
 */
public final class HostGl {

  private HostGl() {}

  /** {@code EGL_MESA_platform_surfaceless}. */
  private static final int PLATFORM_SURFACELESS_MESA = 0x31DD;

  private static final int EGL_OPENGL_ES2_BIT = 0x4;
  private static final int EGL_OPENGL_ES3_BIT = 0x40;
  private static final int EGL_CONTEXT_CLIENT_VERSION = 0x3098;
  private static final int GL_BGRA_EXT = 0x80E1;
  private static final long DEFAULT_DISPLAY = 0;

  private static final Object LOCK = new Object();
  private static volatile boolean tried;
  private static volatile boolean available;
  private static String status = "not started";
  private static long display;

  /** The host libEGL this runs on, as a path or a name {@code dlopen} finds. */
  private static String library;

  /** The host configs: with an alpha channel, and without (an opaque window's). */
  private static long alphaConfig;

  private static long opaqueConfig;

  /** Whether the opaque config has an alpha channel after all (the host offered none without). */
  private static boolean opaqueHasAlpha;

  /** Whether glReadPixels can read BGRA, the order the simulator's bitmaps keep. */
  private static volatile boolean readsBgra;

  /** The thread's current context, if it is one of the host's; null when it has none. */
  private static final ThreadLocal<Context> CURRENT = new ThreadLocal<>();

  /** A context on the host and the OpenGL ES entry points it was made with. */
  public static final class Context {
    final long handle;
    final boolean alpha;
    volatile GLESCapabilities capabilities;

    Context(long handle, boolean alpha) {
      this.handle = handle;
      this.alpha = alpha;
    }

    public long handle() {
      return handle;
    }
  }

  /** A surface on the host: a pbuffer at the app's surface's size. */
  public static final class Surface {
    final long handle;
    public final int width;
    public final int height;

    /** Whether the pbuffer has an alpha channel: if not, its pixels read back opaque. */
    public final boolean alpha;

    Surface(long handle, int width, int height, boolean alpha) {
      this.handle = handle;
      this.width = width;
      this.height = height;
      this.alpha = alpha;
    }
  }

  /** Whether OpenGL ES runs on the host here, starting it on first use. */
  public static boolean available() {
    if (!tried) {
      synchronized (LOCK) {
        if (!tried) {
          try {
            available = start();
          } catch (Throwable e) {
            status = "unavailable: " + e;
            available = false;
          }
          tried = true;
          System.err.println("android-simulator: OpenGL ES " + status);
        }
      }
    }
    return available;
  }

  /** How OpenGL ES runs: on which host renderer, or why with no GPU. */
  public static String status() {
    available();
    return status;
  }

  /** Whether the calling thread has a host context current. */
  public static boolean isCurrent() {
    return CURRENT.get() != null;
  }

  private static boolean start() {
    String mode = setting();
    if (mode.equals("off") || mode.equals("none")) {
      status = "with no GPU (ANDROID_SIMULATOR_GL=" + mode + ")";
      return false;
    }
    // LWJGL's OpenGL ES entry points come from the EGL chosen here (create below), so the two
    // never come from different copies of the libraries.
    Configuration.OPENGLES_EXPLICIT_INIT.set(true);
    String library = "libEGL (" + Configuration.EGL_LIBRARY_NAME.get("default") + ")";
    long found = headlessDisplay();
    if (found == EGL10.EGL_NO_DISPLAY) {
      // The libEGL found first can be one with no driver: a JDK's own glvnd (Nix's) with no
      // vendor registered. The system's, beside its Mesa, is the one to use then.
      for (String candidate : SYSTEM_EGL) {
        if (!Files.isRegularFile(Path.of(candidate))) continue;
        EGL.destroy();
        EGL.create(candidate);
        library = candidate;
        found = headlessDisplay();
        if (found != EGL10.EGL_NO_DISPLAY) break;
      }
    }
    if (found == EGL10.EGL_NO_DISPLAY) {
      status = "with no GPU: the host's EGL has no display (" + library + ")";
      return false;
    }
    int major;
    int minor;
    try (MemoryStack stack = MemoryStack.stackPush()) {
      IntBuffer majorOut = stack.mallocInt(1);
      IntBuffer minorOut = stack.mallocInt(1);
      if (!EGL10.eglInitialize(found, majorOut, minorOut)) {
        status = "with no GPU: the host's EGL did not initialize";
        return false;
      }
      major = majorOut.get(0);
      minor = minorOut.get(0);
    }
    EGL.createDisplayCapabilities(found, major, minor);
    EGL12.eglBindAPI(EGL12.EGL_OPENGL_ES_API);
    display = found;
    alphaConfig = config(8);
    opaqueConfig = config(0);
    if (alphaConfig == 0) alphaConfig = opaqueConfig;
    if (opaqueConfig == 0) opaqueConfig = alphaConfig;
    opaqueHasAlpha = alphaSize(opaqueConfig) > 0;
    if (alphaConfig == 0) {
      status = "with no GPU: the host's EGL has no OpenGL ES 2 pbuffer config";
      return false;
    }
    GLES.create(EGL.getFunctionProvider());
    // A first context, to learn the renderer (and that OpenGL ES loads at all).
    Context probe = createContext(null, 2, true);
    if (probe == null) {
      status = "with no GPU: the host's EGL made no OpenGL ES context";
      return false;
    }
    Surface surface = createSurface(1, 1, true);
    String renderer;
    try {
      if (!EGL10.eglMakeCurrent(display, surface.handle, surface.handle, probe.handle)) {
        status = "with no GPU: the host's OpenGL ES context could not be made current";
        return false;
      }
      GLESCapabilities capabilities = GLES.createCapabilities();
      probe.capabilities = capabilities;
      readsBgra = capabilities.GL_EXT_read_format_bgra;
      renderer = GLES20.glGetString(GLES20.GL_RENDERER) + ", " + GLES20.glGetString(GLES20.GL_VERSION);
    } finally {
      EGL10.eglMakeCurrent(
          display, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT);
      GLES.setCapabilities(null);
      destroySurface(surface);
      destroyContext(probe);
    }
    status = "on the host: " + renderer + " (EGL " + major + "." + minor + ", " + library + ")";
    HostGl.library = libraryPath(library);
    return true;
  }

  /**
   * The loaded libEGL's path, for a native library to open the very same one ({@link #library}):
   * LWJGL's own record of it, else [fallback] when that is a path, else the soname it loads.
   */
  private static String libraryPath(String fallback) {
    if (EGL.getFunctionProvider() instanceof SharedLibrary shared && shared.getPath() != null) {
      return shared.getPath();
    }
    return fallback.startsWith("/") ? fallback : "libEGL.so.1";
  }

  /**
   * The host's EGL display, initialized and shared: what native code's EGL ({@code
   * host-natives/bionic/egl.c}) hands an APK as its display, so that both run on one host EGL.
   * Zero where the host has none ({@link #available}).
   */
  public static long display() {
    return available() ? display : 0;
  }

  /** The libEGL {@link #display} is on, for native code to open the same library; or null. */
  public static String library() {
    return available() ? library : null;
  }

  /**
   * Readies this class's OpenGL ES calls ({@link #readFrame}) for the context native code made
   * current on the calling thread through the host's EGL directly. False if none is current.
   */
  public static boolean adoptCurrent() {
    if (!available()) return false;
    long context = EGL14.eglGetCurrentContext();
    if (context == EGL10.EGL_NO_CONTEXT) return false;
    Adopted adopted = ADOPTED.get();
    if (adopted.context != context || adopted.capabilities == null) {
      adopted.capabilities = GLES.createCapabilities();
      adopted.context = context;
    } else {
      GLES.setCapabilities(adopted.capabilities);
    }
    return true;
  }

  /** The native context the calling thread's OpenGL ES entry points were last loaded for. */
  private static final class Adopted {
    long context;
    GLESCapabilities capabilities;
  }

  private static final ThreadLocal<Adopted> ADOPTED = ThreadLocal.withInitial(Adopted::new);

  /** The system's libEGL, where Linux distributions keep it. */
  private static final String[] SYSTEM_EGL = {
    "/usr/lib/x86_64-linux-gnu/libEGL.so.1",
    "/usr/lib/aarch64-linux-gnu/libEGL.so.1",
    "/usr/lib64/libEGL.so.1",
    "/usr/lib/libEGL.so.1",
  };

  /**
   * A headless display on the loaded EGL: Mesa's surfaceless platform where there is one, else
   * the default display; {@code EGL_NO_DISPLAY} if neither initializes.
   */
  private static long headlessDisplay() {
    String extensions = EGL10.eglQueryString(EGL10.EGL_NO_DISPLAY, EGL10.EGL_EXTENSIONS);
    long found = EGL10.EGL_NO_DISPLAY;
    if (extensions != null
        && extensions.contains("EGL_EXT_platform_base")
        && extensions.contains("EGL_MESA_platform_surfaceless")) {
      // By address: LWJGL's client capabilities can leave EGL_EXT_platform_base unset where the
      // client extensions have it (glvnd's libEGL).
      long getPlatformDisplay =
          EGL.getFunctionProvider().getFunctionAddress("eglGetPlatformDisplayEXT");
      if (getPlatformDisplay != 0) {
        found = JNI.callPPP(PLATFORM_SURFACELESS_MESA, DEFAULT_DISPLAY, 0L, getPlatformDisplay);
      }
    }
    if (found != EGL10.EGL_NO_DISPLAY && !initialize(found)) found = EGL10.EGL_NO_DISPLAY;
    if (found == EGL10.EGL_NO_DISPLAY) {
      found = EGL10.eglGetDisplay(DEFAULT_DISPLAY);
      if (found != EGL10.EGL_NO_DISPLAY && !initialize(found)) found = EGL10.EGL_NO_DISPLAY;
    }
    return found;
  }

  private static boolean initialize(long display) {
    try (MemoryStack stack = MemoryStack.stackPush()) {
      return EGL10.eglInitialize(display, stack.mallocInt(1), stack.mallocInt(1));
    }
  }

  private static String setting() {
    String value = System.getProperty("android.simulator.gl");
    if (value == null) value = System.getenv("ANDROID_SIMULATOR_GL");
    return value == null ? "auto" : value.trim().toLowerCase(Locale.ROOT);
  }

  private static long config(int alpha) {
    try (MemoryStack stack = MemoryStack.stackPush()) {
      IntBuffer attributes =
          stack.ints(
              EGL10.EGL_SURFACE_TYPE,
              EGL10.EGL_PBUFFER_BIT,
              EGL12.EGL_RENDERABLE_TYPE,
              EGL_OPENGL_ES2_BIT,
              EGL10.EGL_RED_SIZE,
              8,
              EGL10.EGL_GREEN_SIZE,
              8,
              EGL10.EGL_BLUE_SIZE,
              8,
              EGL10.EGL_ALPHA_SIZE,
              alpha,
              EGL10.EGL_DEPTH_SIZE,
              24,
              EGL10.EGL_STENCIL_SIZE,
              8,
              EGL10.EGL_NONE);
      PointerBuffer configs = stack.mallocPointer(16);
      IntBuffer count = stack.mallocInt(1);
      if (!EGL10.eglChooseConfig(display, attributes, configs, count)) return 0;
      // EGL sorts larger colour buffers first: take the first whose alpha is what was asked.
      IntBuffer value = stack.mallocInt(1);
      for (int i = 0; i < count.get(0); i++) {
        long config = configs.get(i);
        EGL10.eglGetConfigAttrib(display, config, EGL10.EGL_ALPHA_SIZE, value);
        if (value.get(0) == alpha) return config;
      }
      return count.get(0) > 0 ? configs.get(0) : 0;
    }
  }

  private static int integer(int name, int[] value) {
    GLES20.glGetIntegerv(name, value);
    return value[0];
  }

  private static int alphaSize(long config) {
    try (MemoryStack stack = MemoryStack.stackPush()) {
      IntBuffer value = stack.mallocInt(1);
      EGL10.eglGetConfigAttrib(display, config, EGL10.EGL_ALPHA_SIZE, value);
      return value.get(0);
    }
  }

  /**
   * A context for OpenGL ES [version] (2 or 3), sharing objects with [share] when given, on a
   * config with an alpha channel or not; null if the host made none.
   */
  public static Context createContext(Context share, int version, boolean alpha) {
    try (MemoryStack stack = MemoryStack.stackPush()) {
      long config = alpha ? alphaConfig : opaqueConfig;
      long handle =
          EGL10.eglCreateContext(
              display,
              config,
              share == null ? EGL10.EGL_NO_CONTEXT : share.handle,
              stack.ints(EGL_CONTEXT_CLIENT_VERSION, Math.max(2, version), EGL10.EGL_NONE));
      if (handle == EGL10.EGL_NO_CONTEXT && version > 2) {
        handle =
            EGL10.eglCreateContext(
                display,
                config,
                share == null ? EGL10.EGL_NO_CONTEXT : share.handle,
                stack.ints(EGL_CONTEXT_CLIENT_VERSION, 2, EGL10.EGL_NONE));
      }
      return handle == EGL10.EGL_NO_CONTEXT ? null : new Context(handle, alpha);
    }
  }

  public static void destroyContext(Context context) {
    if (context == null) return;
    if (CURRENT.get() == context) {
      EGL10.eglMakeCurrent(
          display, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT);
      GLES.setCapabilities(null);
      CURRENT.remove();
    }
    EGL10.eglDestroyContext(display, context.handle);
  }

  /** A pbuffer at [width] × [height] (at least 1 × 1); null if the host made none. */
  public static Surface createSurface(int width, int height, boolean alpha) {
    int w = Math.max(1, width);
    int h = Math.max(1, height);
    try (MemoryStack stack = MemoryStack.stackPush()) {
      long handle =
          EGL10.eglCreatePbufferSurface(
              display,
              alpha ? alphaConfig : opaqueConfig,
              stack.ints(EGL10.EGL_WIDTH, w, EGL10.EGL_HEIGHT, h, EGL10.EGL_NONE));
      return handle == EGL10.EGL_NO_SURFACE
          ? null
          : new Surface(handle, w, h, alpha || opaqueHasAlpha);
    }
  }

  public static void destroySurface(Surface surface) {
    if (surface != null) EGL10.eglDestroySurface(display, surface.handle);
  }

  /**
   * Makes [context] current on the calling thread with [draw] and [read], or releases the
   * thread's context when [context] is null. A context's OpenGL ES entry points are loaded the
   * first time it is made current.
   */
  public static boolean makeCurrent(Surface draw, Surface read, Context context) {
    if (context == null) {
      boolean released =
          EGL10.eglMakeCurrent(
              display, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_SURFACE, EGL10.EGL_NO_CONTEXT);
      GLES.setCapabilities(null);
      CURRENT.remove();
      return released;
    }
    long drawHandle = draw == null ? EGL10.EGL_NO_SURFACE : draw.handle;
    long readHandle = read == null ? drawHandle : read.handle;
    if (!EGL10.eglMakeCurrent(display, drawHandle, readHandle, context.handle)) return false;
    GLESCapabilities capabilities = context.capabilities;
    if (capabilities == null) {
      capabilities = GLES.createCapabilities();
      context.capabilities = capabilities;
    } else {
      GLES.setCapabilities(capabilities);
    }
    CURRENT.set(context);
    return true;
  }

  /**
   * Reads the calling thread's current frame, [width] × [height], into [pixels] top row first,
   * premultiplied, in BGRA byte order when [bgra] or else RGBA (whichever a simulator bitmap keeps:
   * {@code Bitmap.copyPixelsFromBuffer} copies bytes as they are). [scratch] holds the bottom-up
   * rows as read; both hold width × height × 4 bytes. Forces alpha to opaque when [opaque].
   */
  public static void readFrame(
      int width, int height, ByteBuffer scratch, ByteBuffer pixels, boolean bgra, boolean opaque) {
    // The window's frame, tightly packed into client memory, whatever the app left bound or set:
    // its own framebuffer, and on ES 3 a separate read framebuffer, a pixel pack buffer, and
    // pack row length and skips (which would make the read write past [scratch]). All restored.
    GLESCapabilities capabilities = GLES.getCapabilities();
    boolean es3 = capabilities != null && capabilities.GLES30;
    int[] state = new int[1];
    int drawFramebuffer = integer(GLES20.GL_FRAMEBUFFER_BINDING, state);
    int readFramebuffer = es3 ? integer(GLES30.GL_READ_FRAMEBUFFER_BINDING, state) : drawFramebuffer;
    int packBuffer = es3 ? integer(GLES30.GL_PIXEL_PACK_BUFFER_BINDING, state) : 0;
    int alignment = integer(GLES20.GL_PACK_ALIGNMENT, state);
    int rowLength = es3 ? integer(GLES30.GL_PACK_ROW_LENGTH, state) : 0;
    int skipRows = es3 ? integer(GLES30.GL_PACK_SKIP_ROWS, state) : 0;
    int skipPixels = es3 ? integer(GLES30.GL_PACK_SKIP_PIXELS, state) : 0;
    if (es3) {
      if (readFramebuffer != 0) GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, 0);
      if (packBuffer != 0) GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, 0);
      if (rowLength != 0) GLES20.glPixelStorei(GLES30.GL_PACK_ROW_LENGTH, 0);
      if (skipRows != 0) GLES20.glPixelStorei(GLES30.GL_PACK_SKIP_ROWS, 0);
      if (skipPixels != 0) GLES20.glPixelStorei(GLES30.GL_PACK_SKIP_PIXELS, 0);
    } else if (drawFramebuffer != 0) {
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0);
    }
    if (alignment != 4) GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, 4);
    boolean readBgra = bgra && readsBgra;
    boolean swizzle = bgra != readBgra;
    scratch.clear();
    GLES20.glReadPixels(
        0,
        0,
        width,
        height,
        readBgra ? GL_BGRA_EXT : GLES20.GL_RGBA,
        GLES20.GL_UNSIGNED_BYTE,
        scratch);
    if (alignment != 4) GLES20.glPixelStorei(GLES20.GL_PACK_ALIGNMENT, alignment);
    if (es3) {
      if (skipPixels != 0) GLES20.glPixelStorei(GLES30.GL_PACK_SKIP_PIXELS, skipPixels);
      if (skipRows != 0) GLES20.glPixelStorei(GLES30.GL_PACK_SKIP_ROWS, skipRows);
      if (rowLength != 0) GLES20.glPixelStorei(GLES30.GL_PACK_ROW_LENGTH, rowLength);
      if (packBuffer != 0) GLES30.glBindBuffer(GLES30.GL_PIXEL_PACK_BUFFER, packBuffer);
      if (readFramebuffer != 0) {
        GLES30.glBindFramebuffer(GLES30.GL_READ_FRAMEBUFFER, readFramebuffer);
      }
    } else if (drawFramebuffer != 0) {
      GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, drawFramebuffer);
    }
    int row = width * 4;
    pixels.clear();
    for (int y = height - 1; y >= 0; y--) {
      int start = y * row;
      if (!swizzle && !opaque) {
        scratch.limit(start + row).position(start);
        pixels.put(scratch);
        continue;
      }
      for (int x = 0; x < row; x += 4) {
        int i = start + x;
        byte c0 = scratch.get(i);
        byte c1 = scratch.get(i + 1);
        byte c2 = scratch.get(i + 2);
        byte a = opaque ? (byte) 0xFF : scratch.get(i + 3);
        if (swizzle) {
          pixels.put(c2).put(c1).put(c0).put(a);
        } else {
          pixels.put(c0).put(c1).put(c2).put(a);
        }
      }
    }
    scratch.clear();
    pixels.flip();
  }
}
