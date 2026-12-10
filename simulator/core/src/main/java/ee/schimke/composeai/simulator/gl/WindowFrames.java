package ee.schimke.composeai.simulator.gl;

import android.graphics.Bitmap;
import android.graphics.Rect;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowEGL14;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSurfaceView;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * How a frame rendered on the host reaches an app's window, for every OpenGL ES the simulator
 * serves: Java's {@code EGL10} ({@code SimulatorShadowEGLImpl}: {@code GLSurfaceView}, libGDX),
 * an APK's own native EGL on the bionic route ({@code host-natives/bionic/egl.c}, through {@link
 * NativeWindows}: Unity's player), and a host build's frames ({@code SimulatorShadowEGL14#present}:
 * Rive's). One place sizes a window surface, paces swaps to a display's 60 frames a second, reads
 * the current frame back ({@link HostGl#readFrame}) and posts it: to a {@code SurfaceView}'s front
 * buffer, or else drawn on the surface's canvas (a {@code TextureView}'s).
 *
 * <p>The host EGL work (display, configs, contexts, pbuffers) is {@link HostGl}'s.
 */
public final class WindowFrames {

  private WindowFrames() {}

  private static final long FRAME_NANOS = 1_000_000_000L / 60;

  /** When each thread last swapped. */
  private static final ThreadLocal<long[]> LAST_SWAP = ThreadLocal.withInitial(() -> new long[1]);

  /**
   * Waits until a frame's time has passed since the calling thread's last swap, as a display's
   * vsync paces it: a renderer drawing continuously runs at 60 frames a second, not as fast as a
   * core can call it.
   */
  public static void pace() {
    long[] last = LAST_SWAP.get();
    long wait = last[0] + FRAME_NANOS - System.nanoTime();
    if (wait > 0 && wait <= FRAME_NANOS) {
      try {
        Thread.sleep(wait / 1_000_000, (int) (wait % 1_000_000));
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
      }
    }
    last[0] = System.nanoTime();
  }

  /**
   * The size a window surface over [window] has: its surface view's (or its holder's frame), the
   * display's for another {@code Surface}, else 1 × 1.
   */
  public static int[] size(Object window) {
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

  /** The display's size in pixels. */
  public static int[] displaySize() {
    android.util.DisplayMetrics metrics =
        org.robolectric.RuntimeEnvironment.getApplication().getResources().getDisplayMetrics();
    return new int[] {metrics.widthPixels, metrics.heightPixels};
  }

  /** Whether [surface]'s pixels' alpha shows: a surface view's asked for a translucent format. */
  public static boolean translucent(Surface surface) {
    return SimulatorShadowSurfaceView.translucent(surface);
  }

  /** Whether a frame's bytes go B, G, R, A: the order the simulator's bitmaps keep. */
  public static boolean bgra() {
    return SimulatorShadowSurfaceView.bitmapBgra();
  }

  /** Each non-surface-view surface's last frame, which its canvas draws scaled to its size. */
  private static final Map<Surface, Bitmap> FRAMES = new WeakHashMap<>();

  /**
   * Shows a [width] × [height] frame, top row first, premultiplied, in the {@link #bgra} order, on
   * [surface]: a surface view's front buffer, or else drawn on the surface's canvas. False when
   * the surface is gone.
   */
  public static boolean post(Surface surface, ByteBuffer pixels, int width, int height) {
    if (surface == null || pixels == null || width <= 0 || height <= 0) return false;
    if (SimulatorShadowSurfaceView.post(surface, pixels, width, height)) return true;
    Bitmap frame;
    synchronized (FRAMES) {
      frame = FRAMES.get(surface);
      if (frame == null || frame.getWidth() != width || frame.getHeight() != height) {
        frame = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        FRAMES.put(surface, frame);
      }
    }
    synchronized (frame) {
      pixels.rewind();
      frame.copyPixelsFromBuffer(pixels);
      return SimulatorShadowEGL14.draw(surface, frame);
    }
  }

  /**
   * A window surface's memory for reading its frames back: the rows as OpenGL ES reads them and
   * the frame as {@link #post} takes it. One per window surface; used from its rendering thread.
   */
  public static final class Readback {
    private ByteBuffer scratch;
    private ByteBuffer pixels;

    /**
     * Reads the calling thread's current frame, [width] × [height], back and posts it to
     * [window]. [alphaChannel] is whether the surface's config has one: where it has, and the
     * window is opaque, alpha reads as opaque. False when the window is gone.
     */
    public boolean present(Surface window, int width, int height, boolean alphaChannel) {
      if (window == null || width <= 0 || height <= 0) return false;
      ByteBuffer frame = read(width, height, alphaChannel && !translucent(window));
      return post(window, frame, width, height);
    }

    /** The frame, as {@link #present} reads it, without posting it. */
    public ByteBuffer read(int width, int height, boolean opaque) {
      int bytes = width * height * 4;
      if (pixels == null || pixels.capacity() != bytes) {
        scratch = ByteBuffer.allocateDirect(bytes);
        pixels = ByteBuffer.allocateDirect(bytes);
      }
      HostGl.readFrame(width, height, scratch, pixels, bgra(), opaque);
      return pixels;
    }
  }

  /** Each surface's memory for {@link #postRgba}. */
  private static final Map<Surface, ByteBuffer> RGBA_FRAMES = new WeakHashMap<>();

  /**
   * Shows a frame given as [width] × [height] premultiplied RGBA pixels, top row first, on
   * [surface], as {@link #post} does: a host build's frames, which it read back itself, or a
   * native window's locked buffer. Alpha reads as opaque when [opaque].
   */
  public static boolean postRgba(
      Surface surface, ByteBuffer rgba, int width, int height, boolean opaque) {
    if (surface == null || rgba == null || width <= 0 || height <= 0) return false;
    int bytes = width * height * 4;
    if (rgba.capacity() < bytes) return false;
    ByteBuffer frame;
    synchronized (RGBA_FRAMES) {
      frame = RGBA_FRAMES.get(surface);
      if (frame == null || frame.capacity() != bytes) {
        frame = ByteBuffer.allocateDirect(bytes);
        RGBA_FRAMES.put(surface, frame);
      }
    }
    synchronized (frame) {
      boolean swizzle = bgra();
      frame.clear();
      for (int i = 0; i < bytes; i += 4) {
        byte r = rgba.get(i);
        byte g = rgba.get(i + 1);
        byte b = rgba.get(i + 2);
        byte a = opaque ? (byte) 0xFF : rgba.get(i + 3);
        if (swizzle) frame.put(b).put(g).put(r).put(a);
        else frame.put(r).put(g).put(b).put(a);
      }
      frame.flip();
      return post(surface, frame, width, height);
    }
  }
}
