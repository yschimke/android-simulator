package ee.schimke.composeai.simulator.gl;

import android.graphics.Bitmap;
import android.view.Surface;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowEGL14;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowEGLImpl;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowSurfaceView;
import java.nio.ByteBuffer;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The Java side of an APK's own native windows on the bionic route ({@code
 * host-natives/bionic/nativewindow.c}): an {@code ANativeWindow} made from a {@link Surface}
 * asks here for the surface's size, and posts each frame here, whether native OpenGL ES swapped it
 * ({@code egl.c}, a game engine's renderer: Unity's) or the app drew it with {@code
 * ANativeWindow_lock}. Called from native code only, on whichever thread renders.
 */
public final class NativeWindows {

  private NativeWindows() {}

  /** Each non-surface-view surface's last frame, which its canvas draws scaled to its size. */
  private static final Map<Surface, Bitmap> FRAMES = new WeakHashMap<>();

  /** [surface]'s size: its surface view's, or the display's for another surface. */
  public static int[] size(Surface surface) {
    return SimulatorShadowEGLImpl.windowSize(surface);
  }

  /** Whether [surface]'s pixels' alpha shows: a surface view's asked for a translucent format. */
  public static boolean translucent(Surface surface) {
    return SimulatorShadowSurfaceView.translucent(surface);
  }

  /** Whether a frame's bytes go B, G, R, A ({@link SimulatorShadowSurfaceView#bitmapBgra}). */
  public static boolean bgra() {
    return SimulatorShadowSurfaceView.bitmapBgra();
  }

  /**
   * Shows a [width] × [height] frame, top row first in the {@link #bgra} order, on [surface]:
   * a surface view's front buffer, or else drawn on the surface's canvas (a {@code TextureView}'s).
   * False when the surface is gone.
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
}
