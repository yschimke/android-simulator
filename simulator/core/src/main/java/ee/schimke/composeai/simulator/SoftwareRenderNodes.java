package ee.schimke.composeai.simulator;

import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.PixelFormat;
import android.graphics.PorterDuff;
import android.graphics.RenderNode;
import android.media.Image;
import android.media.ImageReader;
import android.view.Surface;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.util.Optional;
import java.util.concurrent.atomic.AtomicLong;

/**
 * {@code Canvas.drawRenderNode} for a software canvas.
 *
 * <p>On a device a {@code RenderNode} only draws into a hardware canvas: {@code Canvas} throws
 * {@code IllegalArgumentException("Software rendering doesn't support drawRenderNode")} otherwise.
 * Wear OS 6's {@code DeclarativeWatchFaceRuntime} caches layers in render nodes and draws them with
 * {@code drawRenderNode} onto whatever canvas it is given, including the software bitmap canvas of
 * {@code renderWatchFaceToBitmap} (a screenshot). A device never asks for that screenshot through a
 * software canvas while the layer cache is on; the simulator does on every {@code dwf-apk} frame,
 * so the face failed whenever the runtime had a cached layer, and the simulator then kept that error
 * until the face was set again.
 *
 * <p>{@link ApkClassConverter} rewrites the APK's {@code Canvas.drawRenderNode} calls to {@link
 * #draw}. A hardware canvas is passed straight through. For a software canvas the node is drawn
 * through a hardware canvas over an {@link ImageReader} surface (the same readback {@link
 * SimulatorShadowSurfaceView} uses), with the software canvas's current matrix, and the pixels are
 * drawn back at identity. The software canvas's clip is not applied to the node.
 *
 * <p>A display list ({@link DisplayListCanvas}) records a node it is given as a raster: its
 * pixels, under the recording's clip. Compose draws a layer onto a software canvas without its
 * node, and so without its {@code RenderEffect} (Haze's blur, a {@code Modifier.blur}): {@link
 * #layerHardware} sends a layer that has one to its node instead, when the canvas records a display
 * list, so the display list shows the effect as the device's own pictures do.
 */
public final class SoftwareRenderNodes {
  private static final AtomicLong DRAW_COUNT = new AtomicLong();
  private static final AtomicLong SOFTWARE_FALLBACK_COUNT = new AtomicLong();

  private SoftwareRenderNodes() {}

  /** Total number of {@link #draw(Canvas, RenderNode)} invocations since process start. */
  public static long drawCount() {
    return DRAW_COUNT.get();
  }

  /** Number of {@link #draw(Canvas, RenderNode)} calls that took the software-canvas fallback. */
  public static long softwareFallbackCount() {
    return SOFTWARE_FALLBACK_COUNT.get();
  }

  /** Replacement for {@code canvas.drawRenderNode(node)} in converted APK code. */
  public static void draw(Canvas canvas, RenderNode node) {
    DRAW_COUNT.incrementAndGet();
    if (canvas.isHardwareAccelerated()) {
      canvas.drawRenderNode(node);
      return;
    }
    SOFTWARE_FALLBACK_COUNT.incrementAndGet();
    if (canvas instanceof DisplayListCanvas recording) {
      if (node.hasDisplayList()) recording.rasterRenderNode(node);
      return;
    }
    int width = canvas.getWidth();
    int height = canvas.getHeight();
    if (width <= 0 || height <= 0 || !node.hasDisplayList()) return;
    Bitmap pixels = render(node, canvas.getMatrix(), width, height);
    if (pixels == null) return;
    canvas.save();
    canvas.setMatrix(null);
    canvas.drawBitmap(pixels, 0f, 0f, null);
    canvas.restore();
    pixels.recycle();
  }

  /**
   * Replacement for the {@code isHardwareAccelerated()} checks of Compose's {@code
   * GraphicsLayer.draw} ({@link ApkClassConverter}): true on a hardware canvas, as before, and also
   * on a {@link DisplayListCanvas} for a {@code layer} with a {@code RenderEffect}. That layer then
   * draws its render node, which {@link #draw} records as pixels with the effect applied, where the
   * software path would have drawn its content without it.
   */
  public static boolean layerHardware(Canvas canvas, Object layer) {
    if (canvas.isHardwareAccelerated()) return true;
    return canvas instanceof DisplayListCanvas && hasRenderEffect(layer);
  }

  private static final ClassValue<Optional<Method>> RENDER_EFFECT =
      new ClassValue<>() {
        @Override
        protected Optional<Method> computeValue(Class<?> type) {
          try {
            return Optional.of(type.getMethod("getRenderEffect"));
          } catch (NoSuchMethodException e) {
            return Optional.empty();
          }
        }
      };

  /** Whether Compose's {@code layer} has a {@code RenderEffect}; false for anything else. */
  static boolean hasRenderEffect(Object layer) {
    if (layer == null) return false;
    Optional<Method> getter = RENDER_EFFECT.get(layer.getClass());
    if (getter.isEmpty()) return false;
    try {
      return getter.get().invoke(layer) != null;
    } catch (ReflectiveOperationException | RuntimeException e) {
      return false;
    }
  }

  /** The nodes given a backdrop render effect ({@link #setBackdropRenderEffect}). */
  private static final java.util.Map<RenderNode, Boolean> BACKDROPS =
      java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());

  private static volatile boolean anyBackdrop;

  // Looked up on first use, not when this class loads: plain-JVM callers (the watch-face
  // profiler's tests) load this class with no android.graphics.RenderNode to find.
  private static final class Backdrop {
    static final Optional<Method> SET = setter();

    private static Optional<Method> setter() {
      try {
        return Optional.of(
            RenderNode.class.getMethod(
                "setBackdropRenderEffect", android.graphics.RenderEffect.class));
      } catch (NoSuchMethodException e) {
        return Optional.empty();
      }
    }
  }

  /**
   * Replacement for {@code RenderNode.setBackdropRenderEffect} (API 37) in converted APK code
   * ({@link ApkClassConverter}): sets it, and notes the node, as the platform offers no getter. A
   * display list draws such a node over what it has recorded so far, the backdrop its effect reads
   * ({@link DisplayListCanvas#rasterRenderNode}).
   */
  public static boolean setBackdropRenderEffect(
      RenderNode node, android.graphics.RenderEffect effect) {
    if (effect == null) {
      BACKDROPS.remove(node);
    } else {
      BACKDROPS.put(node, Boolean.TRUE);
      anyBackdrop = true;
    }
    if (Backdrop.SET.isEmpty()) return false;
    try {
      return (Boolean) Backdrop.SET.get().invoke(node, effect);
    } catch (java.lang.reflect.InvocationTargetException e) {
      if (e.getCause() instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException(e.getCause());
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  /** Whether [node] has a backdrop render effect. */
  static boolean hasBackdrop(RenderNode node) {
    return anyBackdrop && BACKDROPS.containsKey(node);
  }

  /** Whether any node has been given a backdrop render effect: a display list then keeps its images. */
  static boolean anyBackdrop() {
    return anyBackdrop;
  }

  /** {@code node} drawn with {@code matrix} into a {@code width}x{@code height} ARGB bitmap. */
  static Bitmap render(RenderNode node, Matrix matrix, int width, int height) {
    return render(node, matrix, width, height, null);
  }

  /**
   * {@code node} drawn with {@code matrix} over {@code backdrop} (device space, or null for none)
   * into a {@code width}x{@code height} ARGB bitmap: what a backdrop render effect reads is there.
   */
  static Bitmap render(RenderNode node, Matrix matrix, int width, int height, Bitmap backdrop) {
    ImageReader reader = ImageReader.newInstance(width, height, PixelFormat.RGBA_8888, 1);
    Surface surface = reader.getSurface();
    try {
      Canvas hardware = surface.lockHardwareCanvas();
      try {
        hardware.drawColor(Color.TRANSPARENT, PorterDuff.Mode.CLEAR);
        if (backdrop != null) hardware.drawBitmap(backdrop, 0f, 0f, null);
        hardware.concat(matrix);
        hardware.drawRenderNode(node);
      } finally {
        surface.unlockCanvasAndPost(hardware);
      }
      // One acquireNextImage per posted frame: Robolectric's native reader aborts on an acquire
      // with nothing queued (see SimulatorShadowSurfaceView#readBack).
      try (Image image = reader.acquireNextImage()) {
        if (image == null) return null;
        Image.Plane plane = image.getPlanes()[0];
        Bitmap bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
        int rowStride = plane.getRowStride();
        ByteBuffer buffer = plane.getBuffer();
        if (rowStride == width * 4) {
          bitmap.copyPixelsFromBuffer(buffer);
        } else {
          ByteBuffer packed = ByteBuffer.allocate(width * height * 4);
          byte[] row = new byte[width * 4];
          for (int y = 0; y < height; y++) {
            buffer.position(y * rowStride);
            buffer.get(row);
            packed.put(row);
          }
          packed.rewind();
          bitmap.copyPixelsFromBuffer(packed);
        }
        return bitmap;
      }
    } finally {
      surface.release();
      reader.close();
    }
  }
}
