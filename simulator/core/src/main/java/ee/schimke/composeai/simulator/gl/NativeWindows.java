package ee.schimke.composeai.simulator.gl;

import android.view.Surface;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The Java side of an APK's own native windows on the bionic route ({@code
 * host-natives/bionic/nativewindow.c}): an {@code ANativeWindow} made from a {@link Surface} asks
 * here for the surface's size, and its frames reach the surface here, through {@link
 * WindowFrames} as Java's OpenGL ES frames do: one native OpenGL ES swapped ({@link #swap}, from
 * {@code egl.c}: a game engine's renderer, Unity's) or one the app drew with {@code
 * ANativeWindow_lock} ({@link #post}). Called from native code only, on whichever thread renders.
 */
public final class NativeWindows {

  private NativeWindows() {}

  /** Each window's memory for reading its swapped frames back. */
  private static final Map<Surface, WindowFrames.Readback> READBACKS = new WeakHashMap<>();

  /** [surface]'s size: its surface view's, or the display's for another surface. */
  public static int[] size(Surface surface) {
    return WindowFrames.size(surface);
  }

  /**
   * Shows a frame the app drew into the window's buffer ({@code ANativeWindow_lock}): [rgba]
   * holds [width] × [height] RGBA pixels, top row first. [opaqueFormat] is whether the buffer has
   * no alpha (RGBX, or RGB 565 converted); an RGBA buffer is opaque unless its surface is
   * translucent.
   */
  public static boolean post(
      Surface surface, ByteBuffer rgba, int width, int height, boolean opaqueFormat) {
    boolean opaque = opaqueFormat || !WindowFrames.translucent(surface);
    return WindowFrames.postRgba(surface, rgba, width, height, opaque);
  }

  /**
   * A native {@code eglSwapBuffers} of a window surface over [surface]: paces it, and where its
   * [width] × [height] pbuffer is current for drawing on the calling thread ([current]), reads the
   * frame back and posts it. [alphaChannel] is whether the surface's config has one.
   */
  public static boolean swap(
      Surface surface, int width, int height, boolean alphaChannel, boolean current) {
    WindowFrames.pace();
    if (!current || surface == null || !HostGl.adoptCurrent()) return false;
    WindowFrames.Readback readback;
    synchronized (READBACKS) {
      readback = READBACKS.computeIfAbsent(surface, s -> new WindowFrames.Readback());
    }
    synchronized (readback) {
      return readback.present(surface, width, height, alphaChannel);
    }
  }
}
