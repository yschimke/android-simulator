package ee.schimke.composeai.simulator.shadows;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.graphics.SurfaceTexture;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import ee.schimke.composeai.simulator.gl.HostGl;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;
import javax.microedition.khronos.egl.EGL10;
import javax.microedition.khronos.egl.EGLConfig;
import javax.microedition.khronos.egl.EGLContext;
import javax.microedition.khronos.egl.EGLDisplay;
import javax.microedition.khronos.egl.EGLSurface;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.util.ReflectionHelpers;

/**
 * The old {@code EGL10} API ({@code EGLContext.getEGL()}), which {@code GLSurfaceView} and game
 * engines (libGDX) set up OpenGL ES with. A display initializes, a config has the attributes asked
 * for, contexts and window surfaces are made and made current on the calling thread, a surface is
 * the size of the view it was made for, and a swap succeeds, paced at 60 frames a second.
 *
 * <p>Where the host has OpenGL ES ({@link HostGl}: Mesa's EGL on Linux), an OpenGL ES 2 or 3
 * context is a real one on the host, and each surface it is made current with a pbuffer at the
 * surface's size: the app's {@code GLES20} and {@code GLES30} calls draw
 * ({@link SimulatorShadowGLES20}), and each swap of a window surface reads the frame back into the
 * window: a {@code SurfaceView}'s ({@link SimulatorShadowSurfaceView#post}), or another {@code
 * Surface} with a canvas (a {@code TextureView}'s). Without one, or for an OpenGL ES 1 context,
 * the calls answer with no GPU: the renderer runs and draws nothing.
 *
 * <p>Robolectric left these natives answering zero and {@code false}, and served {@code
 * javax.microedition.khronos.egl} from {@code android.jar}'s stubs: Shattered Pixel Dungeon's
 * {@code AndroidLauncher} failed at {@code EGLContext.getEGL()} ("Stub!").
 *
 * <p>Added to the shadow map by {@code SimulatorSandbox}.
 */
@Implements(className = "com.google.android.gles_jni.EGLImpl", isInAndroidSdk = false)
public class SimulatorShadowEGLImpl {

  private static final int EGL_SUCCESS = 0x3000;

  private static final long DISPLAY = 1;
  private static final AtomicLong NEXT = new AtomicLong(2);

  /** Each config's attributes, as its chooser asked for them. */
  private static final Map<Long, Map<Integer, Integer>> CONFIGS = new ConcurrentHashMap<>();

  /** Each window or pbuffer surface. */
  private static final Map<Long, SurfaceRecord> SURFACES = new ConcurrentHashMap<>();

  /** Each context's client version. */
  private static final Map<Long, Integer> CONTEXTS = new ConcurrentHashMap<>();

  /** The host context behind each context that has one. */
  private static final Map<Long, HostGl.Context> HOST_CONTEXTS = new ConcurrentHashMap<>();

  /**
   * A surface: its size, the window it shows in (null for a pbuffer), and once a host context has
   * drawn to it, the host pbuffer and the memory its frames are read back through.
   */
  private static final class SurfaceRecord {
    final int width;
    final int height;
    final boolean alpha;
    final Surface window;

    /** Whether this made {@link #window} (from a {@code SurfaceTexture}), so releases it. */
    final boolean owned;

    HostGl.Surface host;
    ByteBuffer scratch;
    ByteBuffer pixels;
    Bitmap frame;

    SurfaceRecord(int[] size, boolean alpha, Surface window, boolean owned) {
      this.width = size[0];
      this.height = size[1];
      this.alpha = alpha;
      this.window = window;
      this.owned = owned;
    }

    /** The host pbuffer, made on first use. */
    synchronized HostGl.Surface host() {
      if (host == null) host = HostGl.createSurface(width, height, alpha);
      return host;
    }

    synchronized void release() {
      HostGl.destroySurface(host);
      host = null;
      if (owned) window.release();
    }
  }

  /** What each thread has current: display, draw surface, read surface, context. */
  private static final ThreadLocal<long[]> CURRENT = ThreadLocal.withInitial(() -> new long[4]);

  @Implementation
  protected long _eglGetDisplay(Object nativeDisplay) {
    return DISPLAY;
  }

  @Implementation
  protected boolean eglInitialize(EGLDisplay display, int[] version) {
    if (version != null && version.length >= 2) {
      version[0] = 1;
      version[1] = 4;
    }
    return true;
  }

  @Implementation
  protected boolean eglTerminate(EGLDisplay display) {
    return true;
  }

  @Implementation
  protected int eglGetError() {
    return EGL_SUCCESS;
  }

  @Implementation
  protected String eglQueryString(EGLDisplay display, int name) {
    return switch (name) {
      case EGL10.EGL_VENDOR -> "android-simulator";
      case EGL10.EGL_VERSION -> "1.4 android-simulator";
      case EGL10.EGL_EXTENSIONS -> "";
      default -> null;
    };
  }

  /** The configs on offer: red, green, blue and alpha sizes, each with a 24-bit depth and stencil. */
  private static final int[][] COLOURS = {{8, 8, 8, 8}, {8, 8, 8, 0}, {5, 6, 5, 0}};

  private static final int[] SIZES = {
    EGL10.EGL_RED_SIZE,
    EGL10.EGL_GREEN_SIZE,
    EGL10.EGL_BLUE_SIZE,
    EGL10.EGL_ALPHA_SIZE,
    EGL10.EGL_DEPTH_SIZE,
    EGL10.EGL_STENCIL_SIZE
  };

  /**
   * The configs at least as large as each size asked for, largest colour first, as EGL sorts
   * them: RGBA 8888, RGB 888 and RGB 565, each with a 24-bit depth and 8-bit stencil buffer, for
   * OpenGL ES 2 and 3, windows and pbuffers. A chooser matching colour sizes exactly
   * (GLSurfaceView's, libGDX's) finds the one it wants.
   */
  @Implementation
  protected boolean eglChooseConfig(
      EGLDisplay display, int[] attribs, EGLConfig[] configs, int size, int[] count) {
    Map<Integer, Integer> asked = new java.util.HashMap<>();
    if (attribs != null) {
      for (int i = 0; i + 1 < attribs.length && attribs[i] != EGL10.EGL_NONE; i += 2) {
        asked.put(attribs[i], attribs[i + 1]);
      }
    }
    int found = 0;
    for (int[] colour : COLOURS) {
      int[] sizes = {colour[0], colour[1], colour[2], colour[3], 24, 8};
      boolean fits = true;
      for (int k = 0; k < SIZES.length; k++) {
        Integer want = asked.get(SIZES[k]);
        if (want != null && want != -1 && want > sizes[k]) fits = false; // -1 is EGL_DONT_CARE.
      }
      Integer samples = asked.get(EGL10.EGL_SAMPLES);
      if (samples != null && samples > 0) fits = false;
      if (!fits) continue;
      if (configs != null && found < Math.min(size, configs.length)) {
        Map<Integer, Integer> attributes = new java.util.HashMap<>();
        for (int k = 0; k < SIZES.length; k++) attributes.put(SIZES[k], sizes[k]);
        attributes.put(EGL10.EGL_BUFFER_SIZE, colour[0] + colour[1] + colour[2] + colour[3]);
        attributes.put(EGL10.EGL_SAMPLES, 0);
        attributes.put(EGL10.EGL_SAMPLE_BUFFERS, 0);
        attributes.put(EGL10.EGL_RENDERABLE_TYPE, 0x4 | 0x40); // ES 2 and ES 3.
        attributes.put(EGL10.EGL_SURFACE_TYPE, 0x1 | 0x4); // Pbuffer and window.
        attributes.put(EGL10.EGL_CONFIG_CAVEAT, EGL10.EGL_NONE);
        attributes.put(EGL10.EGL_NATIVE_RENDERABLE, 1);
        long id = NEXT.getAndIncrement();
        attributes.put(EGL10.EGL_CONFIG_ID, (int) id);
        CONFIGS.put(id, attributes);
        configs[found] = config(id);
      }
      found++;
    }
    if (count != null && count.length > 0) {
      count[0] = configs == null ? found : Math.min(found, Math.min(size, configs.length));
    }
    return true;
  }

  @Implementation
  protected boolean eglGetConfigs(EGLDisplay display, EGLConfig[] configs, int size, int[] count) {
    return eglChooseConfig(display, null, configs, size, count);
  }

  @Implementation
  protected boolean eglGetConfigAttrib(
      EGLDisplay display, EGLConfig config, int attribute, int[] value) {
    Map<Integer, Integer> attributes = CONFIGS.get(handle(config, "mEGLConfig"));
    Integer answer = attributes == null ? null : attributes.get(attribute);
    if (value != null && value.length > 0) value[0] = answer == null ? 0 : answer;
    return true;
  }

  @Implementation
  protected long _eglCreateContext(
      EGLDisplay display, EGLConfig config, EGLContext share, int[] attribs) {
    int version = 1;
    if (attribs != null) {
      for (int i = 0; i + 1 < attribs.length && attribs[i] != EGL10.EGL_NONE; i += 2) {
        if (attribs[i] == 0x3098) version = attribs[i + 1]; // EGL_CONTEXT_CLIENT_VERSION.
      }
    }
    long id = NEXT.getAndIncrement();
    CONTEXTS.put(id, version);
    if (version >= 2 && HostGl.available()) {
      HostGl.Context host =
          HostGl.createContext(
              HOST_CONTEXTS.get(handle(share, "mEGLContext")), version, alpha(config));
      if (host != null) HOST_CONTEXTS.put(id, host);
    }
    return id;
  }

  /** Whether [config] has an alpha channel. */
  private static boolean alpha(EGLConfig config) {
    Map<Integer, Integer> attributes = CONFIGS.get(handle(config, "mEGLConfig"));
    Integer alpha = attributes == null ? null : attributes.get(EGL10.EGL_ALPHA_SIZE);
    return alpha == null || alpha > 0;
  }

  /** A window surface over the {@link Surface} {@code EGLImpl} found in the window it was given. */
  @Implementation
  protected long _eglCreateWindowSurface(
      EGLDisplay display, EGLConfig config, Object window, int[] attribs) {
    return surface(
        new SurfaceRecord(
            size(window),
            alpha(config),
            window instanceof Surface surface ? surface : null,
            false));
  }

  /** A window surface over a {@code SurfaceTexture}'s (a {@code TextureView}'s) own surface. */
  @Implementation
  protected long _eglCreateWindowSurfaceTexture(
      EGLDisplay display, EGLConfig config, Object window, int[] attribs) {
    if (!(window instanceof SurfaceTexture texture)) {
      return surface(new SurfaceRecord(new int[] {1, 1}, alpha(config), null, false));
    }
    int[] size = TextureFrames.size(texture);
    if (size == null) size = displaySize();
    return surface(new SurfaceRecord(size, alpha(config), new Surface(texture), true));
  }

  @Implementation
  protected long _eglCreatePbufferSurface(EGLDisplay display, EGLConfig config, int[] attribs) {
    int width = 1;
    int height = 1;
    if (attribs != null) {
      for (int i = 0; i + 1 < attribs.length && attribs[i] != EGL10.EGL_NONE; i += 2) {
        if (attribs[i] == EGL10.EGL_WIDTH) width = attribs[i + 1];
        if (attribs[i] == EGL10.EGL_HEIGHT) height = attribs[i + 1];
      }
    }
    return surface(new SurfaceRecord(new int[] {width, height}, alpha(config), null, false));
  }

  @Implementation
  protected void _eglCreatePixmapSurface(
      EGLSurface surface, EGLDisplay display, EGLConfig config, Object pixmap, int[] attribs) {
    ReflectionHelpers.setField(
        surface,
        "mEGLSurface",
        surface(new SurfaceRecord(new int[] {1, 1}, alpha(config), null, false)));
  }

  @Implementation
  protected boolean eglQuerySurface(
      EGLDisplay display, EGLSurface surface, int attribute, int[] value) {
    SurfaceRecord record = SURFACES.get(handle(surface, "mEGLSurface"));
    if (record == null || value == null || value.length == 0) return false;
    if (attribute == EGL10.EGL_WIDTH) value[0] = record.width;
    else if (attribute == EGL10.EGL_HEIGHT) value[0] = record.height;
    else value[0] = 0;
    return true;
  }

  @Implementation
  protected boolean eglQueryContext(
      EGLDisplay display, EGLContext context, int attribute, int[] value) {
    Integer version = CONTEXTS.get(handle(context, "mEGLContext"));
    if (version == null || value == null || value.length == 0) return false;
    value[0] = attribute == 0x3098 ? version : 0;
    return true;
  }

  @Implementation
  protected boolean eglMakeCurrent(
      EGLDisplay display, EGLSurface draw, EGLSurface read, EGLContext context) {
    long[] current = CURRENT.get();
    current[0] = handle(display, "mEGLDisplay");
    current[1] = handle(draw, "mEGLSurface");
    current[2] = handle(read, "mEGLSurface");
    current[3] = handle(context, "mEGLContext");
    HostGl.Context host = HOST_CONTEXTS.get(current[3]);
    if (host == null) {
      // No host context (none, OpenGL ES 1, or no host EGL): the thread draws with no GPU.
      if (HostGl.isCurrent()) HostGl.makeCurrent(null, null, null);
      return true;
    }
    SurfaceRecord drawn = SURFACES.get(current[1]);
    SurfaceRecord readFrom = SURFACES.get(current[2]);
    return HostGl.makeCurrent(
        drawn == null ? null : drawn.host(), readFrom == null ? null : readFrom.host(), host);
  }

  @Implementation
  protected long _eglGetCurrentDisplay() {
    return CURRENT.get()[0];
  }

  @Implementation
  protected long _eglGetCurrentSurface(int readdraw) {
    return CURRENT.get()[readdraw == EGL10.EGL_READ ? 2 : 1];
  }

  @Implementation
  protected long _eglGetCurrentContext() {
    return CURRENT.get()[3];
  }

  /** When each thread last swapped, for pacing. */
  private static final ThreadLocal<long[]> LAST_SWAP = ThreadLocal.withInitial(() -> new long[1]);

  private static final long FRAME_NANOS = 1_000_000_000L / 60;

  /**
   * Succeeds once a frame's time has passed since the thread's last swap, as a display's vsync
   * paces it: a renderer drawing continuously runs at 60 frames a second, not as fast as a core
   * can call it.
   */
  @Implementation
  protected boolean eglSwapBuffers(EGLDisplay display, EGLSurface surface) {
    long[] last = LAST_SWAP.get();
    long wait = last[0] + FRAME_NANOS - System.nanoTime();
    if (wait > 0) {
      try {
        Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    last[0] = System.nanoTime();
    long id = handle(surface, "mEGLSurface");
    SurfaceRecord record = SURFACES.get(id);
    if (record == null) return false;
    if (record.window != null && HostGl.isCurrent() && CURRENT.get()[1] == id) present(record);
    return true;
  }

  /** Reads the host frame of [record], current for drawing, back into its window. */
  private static void present(SurfaceRecord record) {
    HostGl.Surface host = record.host;
    if (host == null) return;
    int width = host.width;
    int height = host.height;
    int bytes = width * height * 4;
    if (record.pixels == null || record.pixels.capacity() != bytes) {
      record.scratch = ByteBuffer.allocateDirect(bytes);
      record.pixels = ByteBuffer.allocateDirect(bytes);
    }
    boolean bgra = SimulatorShadowSurfaceView.bitmapBgra();
    // An opaque window ignores alpha; a pbuffer with no alpha channel reads back opaque already.
    boolean opaque = host.alpha && !SimulatorShadowSurfaceView.translucent(record.window);
    HostGl.readFrame(width, height, record.scratch, record.pixels, bgra, opaque);
    if (SimulatorShadowSurfaceView.post(record.window, record.pixels, width, height)) return;
    // Another surface (a TextureView's): drawn with a canvas.
    if (record.frame == null
        || record.frame.getWidth() != width
        || record.frame.getHeight() != height) {
      record.frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    }
    record.pixels.rewind();
    record.frame.copyPixelsFromBuffer(record.pixels);
    SimulatorShadowEGL14.draw(record.window, record.frame);
  }

  @Implementation
  protected boolean eglDestroySurface(EGLDisplay display, EGLSurface surface) {
    SurfaceRecord record = SURFACES.remove(handle(surface, "mEGLSurface"));
    if (record != null) record.release();
    return true;
  }

  @Implementation
  protected boolean eglDestroyContext(EGLDisplay display, EGLContext context) {
    long id = handle(context, "mEGLContext");
    CONTEXTS.remove(id);
    HostGl.destroyContext(HOST_CONTEXTS.remove(id));
    return true;
  }

  @Implementation
  protected boolean eglReleaseThread() {
    CURRENT.remove();
    if (HostGl.isCurrent()) HostGl.makeCurrent(null, null, null);
    return true;
  }

  @Implementation
  protected boolean eglWaitGL() {
    return true;
  }

  @Implementation
  protected boolean eglWaitNative(int engine, Object bindTarget) {
    return true;
  }

  @Implementation
  protected boolean eglCopyBuffers(EGLDisplay display, EGLSurface surface, Object pixmap) {
    return true;
  }

  @Implementation
  protected static int getInitCount(EGLDisplay display) {
    return 1;
  }

  @Implementation
  protected static void _nativeClassInit() {}

  private static long surface(SurfaceRecord record) {
    long id = NEXT.getAndIncrement();
    SURFACES.put(id, record);
    return id;
  }

  /** The size of the window a surface is made for: a view's, or its holder's frame. */
  /**
   * The size a window surface over [window] has: its surface view's, or the display's for another
   * {@code Surface}. What native code's {@code ANativeWindow} reports too ({@code NativeWindows}).
   */
  public static int[] windowSize(Object window) {
    return size(window);
  }

  private static int[] size(Object window) {
    SurfaceHolder holder = null;
    if (window instanceof SurfaceView view) holder = view.getHolder();
    if (window instanceof SurfaceHolder h) holder = h;
    if (holder != null) {
      Rect frame = holder.getSurfaceFrame();
      if (frame != null && frame.width() > 0 && frame.height() > 0) {
        return new int[] {frame.width(), frame.height()};
      }
    }
    if (window instanceof SurfaceView view && view.getWidth() > 0) {
      return new int[] {view.getWidth(), view.getHeight()};
    }
    if (window instanceof Surface surface) {
      // A surface view's surface (what GLSurfaceView's holder gives EGLImpl) is its holder's size.
      int[] size = SimulatorShadowSurfaceView.surfaceSize(surface);
      if (size != null && size[0] > 0 && size[1] > 0) return size;
      // Another bare Surface does not say its size; the display's is the usual answer.
      return displaySize();
    }
    return new int[] {1, 1};
  }

  private static int[] displaySize() {
    android.util.DisplayMetrics metrics =
        org.robolectric.RuntimeEnvironment.getApplication().getResources().getDisplayMetrics();
    return new int[] {metrics.widthPixels, metrics.heightPixels};
  }

  private static EGLConfig config(long id) {
    try {
      Class<?> type = Class.forName("com.google.android.gles_jni.EGLConfigImpl");
      var constructor = type.getDeclaredConstructor(long.class);
      constructor.setAccessible(true);
      return (EGLConfig) constructor.newInstance(id);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static long handle(Object wrapper, String field) {
    if (wrapper == null) return 0;
    try {
      Long value = ReflectionHelpers.getField(wrapper, field);
      return value == null ? 0 : value;
    } catch (RuntimeException e) {
      return 0;
    }
  }
}
