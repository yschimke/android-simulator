package ee.schimke.composeai.simulator;

import android.graphics.BlendMode;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.NinePatch;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Picture;
import android.graphics.PorterDuff;
import android.graphics.Rect;
import android.graphics.RecordingCanvas;
import android.graphics.RectF;
import android.graphics.Region;
import android.graphics.RenderNode;
import android.graphics.Typeface;
import java.util.Arrays;
import java.util.Deque;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * A {@link Canvas} that records what is drawn on it as {@code displaylist/1} operations
 * ({@link DisplayLists}) rather than drawing pixels: what a frontend redraws itself, at any scale,
 * with its own renderer (CanvasKit or Canvas 2D in a browser, Skia on a desktop).
 *
 * <p>The canvas keeps its own state (matrix, clip, save stack) as any canvas does, over a bitmap of
 * the display's size that nothing is drawn into, so {@code quickReject} and {@code getClipBounds}
 * answer as they would. Each draw records:
 *
 * <ul>
 *   <li>the canvas's whole matrix, as an affine {@code ["matrix", a, b, c, d, e, f]}, whenever it
 *       differs from the last one recorded at this save level: read from the canvas, so a transform
 *       made through any method (a final or hidden one included) is in it;
 *   <li>clips as they are made ({@code clipRect}, {@code clipPath}, and their {@code Out} forms);
 *   <li>the draw itself with its paint, where the frontend can draw it as Android would;
 *   <li>otherwise its pixels: the one call drawn here, in device space, into a bitmap the size of
 *       its clip bounds, as {@code ["raster", x, y, w, h, id]} drawn at identity under the
 *       recorded clip. That covers shaders, color and mask filters, path effects, blend modes,
 *       shadows, perspective, pictures, meshes, vertices, glyph runs and nine-patches.
 * </ul>
 */
public final class DisplayListCanvas extends Canvas {

  private final JSONArray ops = new JSONArray();
  private final DisplayLists.Images images;
  private final int width;
  private final int height;

  /** The matrix last recorded, as Android's 9 values; null for identity. One per save level. */
  private float[] recorded;

  /**
   * A save level the frame knows of: the canvas's save count once it was made, the matrix last
   * recorded below it (null for identity), and whether it is a {@code save} / {@code saveLayer} op
   * (a filtered layer is not: its ops become one raster).
   */
  private record Level(int count, float[] matrix, boolean op) {}

  /**
   * The frame's save levels, innermost first. A {@code restore} is recorded only for one of them,
   * so a frame's saves and restores always balance, whichever of {@code Canvas}'s methods (a hidden
   * one included) made or undid a save.
   */
  private final Deque<Level> levels = new java.util.ArrayDeque<>();

  /**
   * Records a {@code save} for each level the canvas has above the frame's innermost: saves made
   * by a method this class does not see (a hidden {@code Canvas.save(int)}, {@code
   * saveUnclippedLayer}), before a clip or draw inside them is recorded.
   */
  private void syncLevels() {
    int known = levels.isEmpty() ? 1 : levels.peek().count();
    for (int count = known + 1; count <= getSaveCount(); count++) {
      ops.put(new JSONArray().put("save"));
      levels.push(new Level(count, copy(recorded), true));
    }
  }

  /** Pops the frame's levels above [count], recording a restore for each that is an op. */
  private void popLevels(int count) {
    while (!levels.isEmpty() && levels.peek().count() > count) {
      Level level = levels.pop();
      recorded = level.matrix();
      if (level.op()) ops.put(new JSONArray().put("restore"));
    }
  }
  private int rasters;
  private int drawn;

  /**
   * Above 0 while {@code Canvas}'s own state method runs: one overload calls another (a {@code
   * saveLayer} the one with flags), and only the outer call is recorded.
   */
  private int nested;

  /** A path clip in device space that the format cannot carry, and the save level it was made at. */
  private record UnwalkableClip(Path path, boolean out, int level) {}

  private final java.util.List<UnwalkableClip> unwalkable = new java.util.ArrayList<>();

  /** Forgets the unwalkable clips a restore took away. */
  private void restored() {
    int level = getSaveCount();
    unwalkable.removeIf(clip -> clip.level() > level);
  }

  private int nest(java.util.function.IntSupplier call) {
    nested++;
    try {
      return call.getAsInt();
    } finally {
      nested--;
    }
  }

  private boolean nest(java.util.function.BooleanSupplier call) {
    nested++;
    try {
      return call.getAsBoolean();
    } finally {
      nested--;
    }
  }

  DisplayListCanvas(int width, int height, DisplayLists.Images images) {
    // State only: clips and quickReject need a device size; nothing is drawn into it.
    super(Bitmap.createBitmap(Math.max(1, width), Math.max(1, height), Bitmap.Config.ALPHA_8));
    this.width = width;
    this.height = height;
    this.images = images;
  }

  JSONArray ops() {
    return ops;
  }

  /** Draws recorded as their pixels ({@code raster}), out of all draws. */
  int rasters() {
    return rasters;
  }

  int draws() {
    return drawn;
  }

  // -----------------------------------------------------------------------------------------------
  // State

  @Override
  public int save() {
    if (nested != 0) return nest(() -> super.save());
    op("save");
    float[] below = copy(recorded);
    int count = nest(() -> super.save());
    levels.push(new Level(getSaveCount(), below, true));
    return count;
  }

  @Override
  public int saveLayer(RectF bounds, Paint paint, int saveFlags) {
    return layer(bounds, paint, () -> super.saveLayer(bounds, paint, saveFlags));
  }

  @Override
  public int saveLayer(RectF bounds, Paint paint) {
    return layer(bounds, paint, () -> super.saveLayer(bounds, paint));
  }

  @Override
  public int saveLayer(float left, float top, float right, float bottom, Paint paint, int flags) {
    return layer(
        new RectF(left, top, right, bottom),
        paint,
        () -> super.saveLayer(left, top, right, bottom, paint, flags));
  }

  @Override
  public int saveLayer(float left, float top, float right, float bottom, Paint paint) {
    return layer(
        new RectF(left, top, right, bottom),
        paint,
        () -> super.saveLayer(left, top, right, bottom, paint));
  }

  @Override
  public int saveLayerAlpha(RectF bounds, int alpha, int saveFlags) {
    return layerAlpha(bounds, alpha, () -> super.saveLayerAlpha(bounds, alpha, saveFlags));
  }

  @Override
  public int saveLayerAlpha(RectF bounds, int alpha) {
    return layerAlpha(bounds, alpha, () -> super.saveLayerAlpha(bounds, alpha));
  }

  @Override
  public int saveLayerAlpha(
      float left, float top, float right, float bottom, int alpha, int saveFlags) {
    return layerAlpha(
        new RectF(left, top, right, bottom),
        alpha,
        () -> super.saveLayerAlpha(left, top, right, bottom, alpha, saveFlags));
  }

  @Override
  public int saveLayerAlpha(float left, float top, float right, float bottom, int alpha) {
    return layerAlpha(
        new RectF(left, top, right, bottom),
        alpha,
        () -> super.saveLayerAlpha(left, top, right, bottom, alpha));
  }

  private int layer(RectF bounds, Paint paint, java.util.function.IntSupplier save) {
    if (nested == 0 && filters(paint)) {
      // Recorded as usual until its restore, then drawn as one raster through its paint.
      syncLevels();
      syncMatrix();
      float[] below = copy(recorded);
      FilteredLayer layer =
          new FilteredLayer(
              ops.length(), copy(recorded), bounds == null ? null : new RectF(bounds), new Paint(paint));
      int count = nest(save);
      layer.level = getSaveCount();
      levels.push(new Level(layer.level, below, false));
      filtered.push(layer);
      return count;
    }
    return layerAlpha(bounds, paint == null ? 255 : paint.getAlpha(), save);
  }

  /** Whether [paint] does more to a layer than its alpha: a color filter or a blend mode. */
  private static boolean filters(Paint paint) {
    if (paint == null) return false;
    if (paint.getColorFilter() != null || paint.getXfermode() != null) return true;
    // Blend modes are API 29; before it, a mode is an Xfermode.
    if (android.os.Build.VERSION.SDK_INT < 29) return false;
    BlendMode mode = paint.getBlendMode();
    return mode != null && mode != BlendMode.SRC_OVER;
  }

  /** A layer whose paint the format cannot carry, open since op [start]. */
  private static final class FilteredLayer {
    final int start;
    final float[] matrix;
    final RectF bounds;
    final Paint paint;
    int level;

    FilteredLayer(int start, float[] matrix, RectF bounds, Paint paint) {
      this.start = start;
      this.matrix = matrix;
      this.bounds = bounds;
      this.paint = paint;
    }
  }

  private final java.util.ArrayDeque<FilteredLayer> filtered = new java.util.ArrayDeque<>();

  /** The bitmaps drawn while a filtered layer is open, by id, to draw it from its ops. */
  private final java.util.Map<String, Bitmap> layerImages = new java.util.HashMap<>();

  /**
   * The bitmaps this frame has drawn, by id, once any node has a backdrop render effect: the
   * frame so far replayed is what such a node's effect reads ({@link #rasterOverBackdrop}).
   */
  private final java.util.Map<String, Bitmap> frameImages = new java.util.HashMap<>();

  /**
   * Replaces [layer]'s ops, now restored, with one raster: the ops drawn again into a layer with
   * its paint, under the matrix and clips it was made with.
   */
  private void finish(FilteredLayer layer) {
    JSONArray content = new JSONArray();
    float[] start = layer.matrix == null ? IDENTITY : layer.matrix;
    content.put(
        new JSONArray()
            .put("matrix")
            .put(DisplayLists.number(start[Matrix.MSCALE_X]))
            .put(DisplayLists.number(start[Matrix.MSKEW_Y]))
            .put(DisplayLists.number(start[Matrix.MSKEW_X]))
            .put(DisplayLists.number(start[Matrix.MSCALE_Y]))
            .put(DisplayLists.number(start[Matrix.MTRANS_X]))
            .put(DisplayLists.number(start[Matrix.MTRANS_Y])));
    for (int i = layer.start; i < ops.length(); i++) content.put(ops.opt(i));
    while (ops.length() > layer.start) ops.remove(ops.length() - 1);
    java.util.Map<String, Bitmap> images = new java.util.HashMap<>(layerImages);
    if (filtered.isEmpty()) layerImages.clear();
    Matrix local = getMatrix();
    raster(
        c -> {
          // [c] draws in local space; the content's matrices are the device's, so under [c]'s own
          // offset alone.
          c.saveLayer(layer.bounds, layer.paint);
          Matrix offset = new Matrix(c.getMatrix());
          Matrix inverse = new Matrix();
          if (local.invert(inverse)) offset.preConcat(inverse);
          c.setMatrix(offset);
          try {
            DisplayLists.replay(new JSONObject().put("ops", content), c, images);
          } catch (org.json.JSONException e) {
            throw new IllegalStateException(e);
          }
          c.restore();
        });
  }

  /**
   * A layer: what is drawn until its restore, composited with [alpha]. A layer whose paint does
   * more ({@link #filters}) is drawn as pixels instead.
   */
  private int layerAlpha(RectF bounds, int alpha, java.util.function.IntSupplier save) {
    if (nested != 0) return nest(save);
    syncMatrix();
    float[] below = copy(recorded);
    op("saveLayer", bounds == null ? JSONObject.NULL : rect(bounds), alpha);
    int count = nest(save);
    levels.push(new Level(getSaveCount(), below, true));
    return count;
  }

  @Override
  public void restore() {
    boolean closes =
        nested == 0 && !filtered.isEmpty() && filtered.peek().level == getSaveCount();
    if (nested == 0) popLevels(getSaveCount() - 1);
    nest(
        () -> {
          super.restore(); // at the bottom, throws as Canvas does
          return 0;
        });
    restored();
    if (closes) finish(filtered.pop());
  }

  @Override
  public void restoreToCount(int saveCount) {
    if (nested == 0 && saveCount >= 1 && !filtered.isEmpty()) {
      // A restore at a time, so each filtered layer is drawn at its own.
      while (getSaveCount() > saveCount) restore();
      return;
    }
    if (nested == 0) popLevels(Math.max(saveCount, 1));
    nest(
        () -> {
          super.restoreToCount(saveCount);
          return 0;
        });
    restored();
  }

  // -----------------------------------------------------------------------------------------------
  // Clips

  @Override
  public boolean clipRect(RectF rect) {
    if (nested == 0) clip(rect.left, rect.top, rect.right, rect.bottom, "intersect");
    return nest(() -> super.clipRect(rect));
  }

  @Override
  public boolean clipRect(Rect rect) {
    if (nested == 0) clip(rect.left, rect.top, rect.right, rect.bottom, "intersect");
    return nest(() -> super.clipRect(rect));
  }

  @Override
  public boolean clipRect(float left, float top, float right, float bottom) {
    if (nested == 0) clip(left, top, right, bottom, "intersect");
    return nest(() -> super.clipRect(left, top, right, bottom));
  }

  @Override
  public boolean clipRect(int left, int top, int right, int bottom) {
    if (nested == 0) clip(left, top, right, bottom, "intersect");
    return nest(() -> super.clipRect(left, top, right, bottom));
  }

  @Override
  @SuppressWarnings("deprecation")
  public boolean clipRect(RectF rect, Region.Op op) {
    if (nested == 0) clip(rect.left, rect.top, rect.right, rect.bottom, opName(op));
    return nest(() -> super.clipRect(rect, op));
  }

  @Override
  @SuppressWarnings("deprecation")
  public boolean clipRect(Rect rect, Region.Op op) {
    if (nested == 0) clip(rect.left, rect.top, rect.right, rect.bottom, opName(op));
    return nest(() -> super.clipRect(rect, op));
  }

  @Override
  @SuppressWarnings("deprecation")
  public boolean clipRect(float left, float top, float right, float bottom, Region.Op op) {
    if (nested == 0) clip(left, top, right, bottom, opName(op));
    return nest(() -> super.clipRect(left, top, right, bottom, op));
  }

  @Override
  public boolean clipOutRect(RectF rect) {
    if (nested == 0) clip(rect.left, rect.top, rect.right, rect.bottom, "difference");
    return nest(() -> super.clipOutRect(rect));
  }

  @Override
  public boolean clipOutRect(Rect rect) {
    if (nested == 0) clip(rect.left, rect.top, rect.right, rect.bottom, "difference");
    return nest(() -> super.clipOutRect(rect));
  }

  @Override
  public boolean clipOutRect(float left, float top, float right, float bottom) {
    if (nested == 0) clip(left, top, right, bottom, "difference");
    return nest(() -> super.clipOutRect(left, top, right, bottom));
  }

  @Override
  public boolean clipOutRect(int left, int top, int right, int bottom) {
    if (nested == 0) clip(left, top, right, bottom, "difference");
    return nest(() -> super.clipOutRect(left, top, right, bottom));
  }

  @Override
  public boolean clipPath(Path path) {
    if (nested == 0) clipPath(path, "intersect");
    return nest(() -> super.clipPath(path));
  }

  @Override
  @SuppressWarnings("deprecation")
  public boolean clipPath(Path path, Region.Op op) {
    if (nested == 0) clipPath(path, opName(op));
    return nest(() -> super.clipPath(path, op));
  }

  @Override
  public boolean clipOutPath(Path path) {
    if (nested == 0) clipPath(path, "difference");
    return nest(() -> super.clipOutPath(path));
  }

  private void clip(float left, float top, float right, float bottom, String op) {
    if (!syncMatrix() && isClip(op)) {
      unwalkable(rectPath(left, top, right, bottom), op);
      return;
    }
    op("clipRect", left, top, right, bottom, op);
  }

  private static Path rectPath(float left, float top, float right, float bottom) {
    Path path = new Path();
    path.addRect(left, top, right, bottom, Path.Direction.CW);
    return path;
  }

  private static boolean isClip(String op) {
    return "intersect".equals(op) || "difference".equals(op);
  }

  /**
   * Keeps [path] (in local space), clipped with [op], as a clip in device space that the draws
   * under it are rastered through.
   */
  private void unwalkable(Path path, String op) {
    Path device = new Path();
    path.transform(getMatrix(), device);
    unwalkable.add(new UnwalkableClip(device, "difference".equals(op), getSaveCount()));
  }

  private void clipPath(Path path, String op) {
    // Under perspective the clip is somewhere the recorded (affine) matrix cannot place it: the
    // draws under it are pixels anyway, clipped by it in device space.
    if (!syncMatrix() && isClip(op)) {
      unwalkable(path, op);
      return;
    }
    JSONObject svg = DisplayLists.path(path);
    if (svg == null) {
      // A path this platform cannot walk (before API 34): draws under it become pixels, clipped by
      // the path itself, until it is restored away. An intersection with the path's inside also
      // records its bounds, which the frontend can clip to; one with an inverse path's outside, or
      // a difference, records nothing.
      unwalkable(path, op);
      if ("intersect".equals(op) && !path.isInverseFillType()) {
        RectF bounds = new RectF();
        path.computeBounds(bounds, true);
        op("clipRect", bounds.left, bounds.top, bounds.right, bounds.bottom, op);
      }
      return;
    }
    // An inverse fill clips out the path's inside.
    if (svg.optBoolean("inverse")) op = "intersect".equals(op) ? "difference" : "intersect";
    if ("difference".equals(op)) {
      // A frontend subtracts a path as a big rectangle plus the path (Canvas 2D has no clip-out):
      // even-odd, which counts a winding path's overlapping contours wrong, or wound by nesting
      // (Remote Compose), which counts an even-odd path's crossing contours wrong. Simplified, a
      // path has neither, and its even-odd and winding areas are the same.
      JSONObject simple = DisplayLists.path(simplified(path));
      if (simple != null) svg = simple;
    }
    op("clipPath", svg, op);
  }

  /** [path]'s inside, by its own fill rule, as non-overlapping contours, its fill not inverse. */
  private static Path simplified(Path path) {
    Path inside = new Path(path);
    boolean evenOdd =
        path.getFillType() == Path.FillType.EVEN_ODD
            || path.getFillType() == Path.FillType.INVERSE_EVEN_ODD;
    inside.setFillType(evenOdd ? Path.FillType.EVEN_ODD : Path.FillType.WINDING);
    Path simple = new Path();
    return simple.op(inside, inside, Path.Op.UNION) ? simple : inside;
  }

  @SuppressWarnings("deprecation")
  private static String opName(Region.Op op) {
    if (op == Region.Op.INTERSECT) return "intersect";
    if (op == Region.Op.DIFFERENCE) return "difference";
    return op.name().toLowerCase(java.util.Locale.ROOT);
  }

  // -----------------------------------------------------------------------------------------------
  // Draws

  @Override
  public void drawColor(int color) {
    draw(() -> op("color", color), c -> c.drawColor(color));
  }

  @Override
  public void drawColor(long color) {
    int argb = android.graphics.Color.toArgb(color);
    draw(() -> op("color", argb), c -> c.drawColor(color));
  }

  @Override
  public void drawColor(int color, PorterDuff.Mode mode) {
    if (mode == PorterDuff.Mode.SRC_OVER) {
      drawColor(color);
    } else if (mode == PorterDuff.Mode.CLEAR || mode == PorterDuff.Mode.SRC) {
      composite(mode == PorterDuff.Mode.CLEAR ? 0 : color, mode == PorterDuff.Mode.CLEAR);
    } else {
      raster(c -> c.drawColor(color, mode));
    }
  }

  @Override
  public void drawColor(int color, BlendMode mode) {
    if (mode == BlendMode.SRC_OVER) {
      drawColor(color);
    } else if (mode == BlendMode.CLEAR || mode == BlendMode.SRC) {
      composite(mode == BlendMode.CLEAR ? 0 : color, mode == BlendMode.CLEAR);
    } else {
      raster(c -> c.drawColor(color, mode));
    }
  }

  @Override
  public void drawColor(long color, BlendMode mode) {
    drawColor(android.graphics.Color.toArgb(color), mode);
  }

  @Override
  public void drawARGB(int a, int r, int g, int b) {
    drawColor(android.graphics.Color.argb(a, r, g, b));
  }

  @Override
  public void drawRGB(int r, int g, int b) {
    drawColor(android.graphics.Color.rgb(r, g, b));
  }

  @Override
  public void drawPaint(Paint paint) {
    shape(paint, p -> op("paint", p), c -> c.drawPaint(paint));
  }

  @Override
  public void drawRect(RectF rect, Paint paint) {
    drawRect(rect.left, rect.top, rect.right, rect.bottom, paint);
  }

  @Override
  public void drawRect(Rect r, Paint paint) {
    drawRect(r.left, r.top, r.right, r.bottom, paint);
  }

  @Override
  public void drawRect(float left, float top, float right, float bottom, Paint paint) {
    shape(
        paint,
        p -> op("rect", left, top, right, bottom, p),
        c -> c.drawRect(left, top, right, bottom, paint));
  }

  @Override
  public void drawRoundRect(RectF rect, float rx, float ry, Paint paint) {
    drawRoundRect(rect.left, rect.top, rect.right, rect.bottom, rx, ry, paint);
  }

  @Override
  public void drawRoundRect(
      float left, float top, float right, float bottom, float rx, float ry, Paint paint) {
    shape(
        paint,
        p ->
            op(
                "rrect",
                Math.min(left, right),
                Math.min(top, bottom),
                Math.max(left, right),
                Math.max(top, bottom),
                rx,
                ry,
                p),
        c -> c.drawRoundRect(left, top, right, bottom, rx, ry, paint));
  }

  @Override
  public void drawDoubleRoundRect(
      RectF outer, float outerRx, float outerRy, RectF inner, float innerRx, float innerRy,
      Paint paint) {
    raster(c -> c.drawDoubleRoundRect(outer, outerRx, outerRy, inner, innerRx, innerRy, paint));
  }

  @Override
  public void drawDoubleRoundRect(RectF outer, float[] outerRadii, RectF inner, float[] innerRadii, Paint paint) {
    raster(c -> c.drawDoubleRoundRect(outer, outerRadii, inner, innerRadii, paint));
  }

  @Override
  public void drawOval(RectF oval, Paint paint) {
    drawOval(oval.left, oval.top, oval.right, oval.bottom, paint);
  }

  @Override
  public void drawOval(float left, float top, float right, float bottom, Paint paint) {
    shape(
        paint,
        p ->
            op(
                "oval",
                Math.min(left, right),
                Math.min(top, bottom),
                Math.max(left, right),
                Math.max(top, bottom),
                p),
        c -> c.drawOval(left, top, right, bottom, paint));
  }

  @Override
  public void drawCircle(float cx, float cy, float radius, Paint paint) {
    // A negative radius draws nothing.
    if (radius < 0) return;
    shape(
        paint,
        p -> op("oval", cx - radius, cy - radius, cx + radius, cy + radius, p),
        c -> c.drawCircle(cx, cy, radius, paint));
  }

  @Override
  public void drawArc(
      RectF oval, float startAngle, float sweepAngle, boolean useCenter, Paint paint) {
    drawArc(oval.left, oval.top, oval.right, oval.bottom, startAngle, sweepAngle, useCenter, paint);
  }

  @Override
  public void drawArc(
      float left, float top, float right, float bottom, float startAngle, float sweepAngle,
      boolean useCenter, Paint paint) {
    shape(
        paint,
        p ->
            op(
                "arc",
                Math.min(left, right),
                Math.min(top, bottom),
                Math.max(left, right),
                Math.max(top, bottom),
                startAngle,
                sweepAngle,
                useCenter,
                p),
        c -> c.drawArc(left, top, right, bottom, startAngle, sweepAngle, useCenter, paint));
  }

  @Override
  public void drawLine(float startX, float startY, float stopX, float stopY, Paint paint) {
    shape(
        stroked(paint),
        p -> op("line", startX, startY, stopX, stopY, p),
        c -> c.drawLine(startX, startY, stopX, stopY, paint));
  }

  @Override
  public void drawLines(float[] pts, int offset, int count, Paint paint) {
    shape(
        stroked(paint),
        p -> {
          for (int i = offset; i + 3 < offset + count; i += 4) {
            op("line", pts[i], pts[i + 1], pts[i + 2], pts[i + 3], p);
          }
        },
        c -> c.drawLines(pts, offset, count, paint));
  }

  @Override
  public void drawLines(float[] pts, Paint paint) {
    drawLines(pts, 0, pts.length, paint);
  }

  /**
   * [paint] as a line draws with it: a line is stroked whatever the paint's style, with its width
   * and cap, so a fill paint is recorded as a stroke.
   */
  private static Paint stroked(Paint paint) {
    if (paint == null || paint.getStyle() == Paint.Style.STROKE) return paint;
    Paint stroke = new Paint(paint);
    stroke.setStyle(Paint.Style.STROKE);
    return stroke;
  }

  @Override
  public void drawPoint(float x, float y, Paint paint) {
    raster(c -> c.drawPoint(x, y, paint));
  }

  @Override
  public void drawPoints(float[] pts, int offset, int count, Paint paint) {
    raster(c -> c.drawPoints(pts, offset, count, paint));
  }

  @Override
  public void drawPoints(float[] pts, Paint paint) {
    raster(c -> c.drawPoints(pts, paint));
  }

  @Override
  public void drawPath(Path path, Paint paint) {
    JSONObject svg = DisplayLists.path(path);
    if (svg == null || svg.optBoolean("inverse")) {
      raster(c -> c.drawPath(path, paint));
      return;
    }
    shape(paint, p -> op("path", svg, p), c -> c.drawPath(path, paint));
  }

  // Text: as text, which the frontend shapes and draws with its own fonts.

  @Override
  public void drawText(char[] text, int index, int count, float x, float y, Paint paint) {
    text(new String(text, index, count), x, y, null, paint, c -> c.drawText(text, index, count, x, y, paint));
  }

  @Override
  public void drawText(String text, float x, float y, Paint paint) {
    text(text, x, y, null, paint, c -> c.drawText(text, x, y, paint));
  }

  @Override
  public void drawText(String text, int start, int end, float x, float y, Paint paint) {
    text(text.substring(start, end), x, y, null, paint, c -> c.drawText(text, start, end, x, y, paint));
  }

  @Override
  public void drawText(CharSequence text, int start, int end, float x, float y, Paint paint) {
    text(
        text.subSequence(start, end).toString(),
        x,
        y,
        null,
        paint,
        c -> c.drawText(text, start, end, x, y, paint));
  }

  @Override
  public void drawTextRun(
      char[] text, int index, int count, int contextIndex, int contextCount, float x, float y,
      boolean isRtl, Paint paint) {
    if (contextIndex < index || contextIndex + contextCount > index + count) {
      // Shaped with characters outside the run (an Arabic word split by color): the frontend would
      // shape the run alone, so it crosses as pixels.
      raster(c -> c.drawTextRun(text, index, count, contextIndex, contextCount, x, y, isRtl, paint));
      return;
    }
    text(
        new String(text, index, count),
        x,
        y,
        isRtl ? "rtl" : "ltr",
        paint,
        c -> c.drawTextRun(text, index, count, contextIndex, contextCount, x, y, isRtl, paint));
  }

  @Override
  public void drawTextRun(
      CharSequence text, int start, int end, int contextStart, int contextEnd, float x, float y,
      boolean isRtl, Paint paint) {
    if (contextStart < start || contextEnd > end) {
      // As above: a run shaped with its neighbors is pixels.
      raster(c -> c.drawTextRun(text, start, end, contextStart, contextEnd, x, y, isRtl, paint));
      return;
    }
    text(
        text.subSequence(start, end).toString(),
        x,
        y,
        isRtl ? "rtl" : "ltr",
        paint,
        c -> c.drawTextRun(text, start, end, contextStart, contextEnd, x, y, isRtl, paint));
  }

  @Override
  public void drawTextRun(
      android.graphics.text.MeasuredText text, int start, int end, int contextStart,
      int contextEnd, float x, float y, boolean isRtl, Paint paint) {
    raster(c -> c.drawTextRun(text, start, end, contextStart, contextEnd, x, y, isRtl, paint));
  }

  @Override
  public void drawTextOnPath(
      char[] text, int index, int count, Path path, float hOffset, float vOffset, Paint paint) {
    raster(c -> c.drawTextOnPath(text, index, count, path, hOffset, vOffset, paint));
  }

  @Override
  public void drawTextOnPath(String text, Path path, float hOffset, float vOffset, Paint paint) {
    raster(c -> c.drawTextOnPath(text, path, hOffset, vOffset, paint));
  }

  @Override
  @SuppressWarnings("deprecation")
  public void drawPosText(char[] text, int index, int count, float[] pos, Paint paint) {
    raster(c -> c.drawPosText(text, index, count, pos, paint));
  }

  @Override
  @SuppressWarnings("deprecation")
  public void drawPosText(String text, float[] pos, Paint paint) {
    raster(c -> c.drawPosText(text, pos, paint));
  }

  @Override
  public void drawGlyphs(
      int[] glyphIds, int glyphIdOffset, float[] positions, int positionOffset, int glyphCount,
      android.graphics.fonts.Font font, Paint paint) {
    raster(
        c ->
            c.drawGlyphs(
                glyphIds, glyphIdOffset, positions, positionOffset, glyphCount, font, paint));
  }

  /**
   * Text: [direction] is a run's ({@code ltr} or {@code rtl}), laid out in that direction in the
   * order given; null for plain text, laid out bidirectionally as {@code drawText} lays it out.
   */
  private void text(
      String text, float x, float y, String direction, Paint paint, Consumer<Canvas> pixels) {
    JSONObject p = DisplayLists.paint(paint, true);
    if (p == null || privateUse(text)) {
      raster(pixels);
      return;
    }
    Typeface face = paint.getTypeface();
    if (face != null && DisplayLists.systemFamily(face) == null) {
      // An app's own font (Jetsnack's Karla), which no frontend has: the text names the font's
      // file, sent with the frame once, so a frontend draws it in the face the app drew it in.
      DisplayLists.FontFile file = DisplayLists.fontFile(face);
      if (file == null) {
        raster(pixels);
        return;
      }
      // A Google Font the app downloaded through the host's cache is named, not sent: a frontend
      // fetches the family from that cache, once, as the app did.
      String google = GoogleFontsCache.family(file.digest);
      try {
        if (google != null) {
          p.put("google", google);
          DisplayLists.googleFace(
              google, p.optInt("weight", 400), p.optBoolean("italic"), face);
        } else {
          p.put("font", images.font(file));
        }
      } catch (org.json.JSONException e) {
        throw new IllegalStateException(e);
      }
    }
    if (paint.getLetterSpacing() != 0f) advances(text, paint, p);
    draw(
        () -> {
          if (direction != null) {
            op("text", text, x, y, p, direction);
          } else {
            op("text", text, x, y, p);
          }
        },
        pixels);
  }

  /**
   * Whether [text] has a private-use character: an icon font's glyph (Material Symbols, React
   * Native's vector icons), which a frontend drawing the system face has no glyph for. Such text
   * is recorded as its pixels.
   */
  static boolean privateUse(String text) {
    for (int i = 0; i < text.length(); ) {
      int cp = text.codePointAt(i);
      if (Character.getType(cp) == Character.PRIVATE_USE) return true;
      i += Character.charCount(cp);
    }
    return false;
  }

  /**
   * Letter-spaced text's {@code advances}: each UTF-16 char's advance, the spacing included (0 for
   * the rest of a cluster), so a frontend without letter spacing can place its clusters. Only for
   * a face the frontend has (an app's own font sent with the frame, or the system face its {@code
   * family} names), whose glyphs fit these advances.
   */
  private static void advances(String text, Paint paint, JSONObject p) {
    float[] widths = new float[text.length()];
    paint.getTextWidths(text, widths);
    // Only for a face the frontend has: the app's own font sent with the frame, or the system face
    // its family names (another face's advances would not fit that face's glyphs).
    if (!p.has("font")
        && !p.has("google")
        && !Arrays.equals(widths, systemWidths(text, paint, p.optString("family")))) {
      return;
    }
    JSONArray advances = new JSONArray();
    for (float width : widths) advances.put(DisplayLists.number(width));
    try {
      p.put("advances", advances);
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  /** [text]'s widths in the system face of [family], at [paint]'s weight and style. */
  private static float[] systemWidths(String text, Paint paint, String family) {
    Typeface face = paint.getTypeface();
    Typeface base =
        switch (family) {
          case "serif" -> Typeface.SERIF;
          case "monospace" -> Typeface.MONOSPACE;
          default -> Typeface.SANS_SERIF;
        };
    Paint system = new Paint(paint);
    system.setTypeface(
        face == null ? base : Typeface.create(base, face.getWeight(), face.isItalic()));
    float[] widths = new float[text.length()];
    system.getTextWidths(text, widths);
    return widths;
  }

  // Images

  @Override
  public void drawBitmap(Bitmap bitmap, float left, float top, Paint paint) {
    image(
        bitmap,
        null,
        // Scaled by the bitmap's density against the canvas's, as Canvas draws it.
        new RectF(
            left,
            top,
            left + bitmap.getScaledWidth(getDensity()),
            top + bitmap.getScaledHeight(getDensity())),
        paint,
        c -> c.drawBitmap(bitmap, left, top, paint));
  }

  @Override
  public void drawBitmap(Bitmap bitmap, Rect src, RectF dst, Paint paint) {
    image(bitmap, src, dst, paint, c -> c.drawBitmap(bitmap, src, dst, paint));
  }

  @Override
  public void drawBitmap(Bitmap bitmap, Rect src, Rect dst, Paint paint) {
    image(bitmap, src, new RectF(dst), paint, c -> c.drawBitmap(bitmap, src, dst, paint));
  }

  @Override
  public void drawBitmap(Bitmap bitmap, Matrix matrix, Paint paint) {
    op("save");
    float[] below = copy(recorded);
    int saved = super.save();
    levels.push(new Level(getSaveCount(), below, true));
    super.concat(matrix);
    // The bitmap's own pixels under the matrix: unlike drawing it at a point, no density scaling.
    RectF size = new RectF(0, 0, bitmap.getWidth(), bitmap.getHeight());
    image(bitmap, null, size, paint, c -> c.drawBitmap(bitmap, null, size, paint));
    restoreToCount(saved);
  }

  @Override
  @SuppressWarnings("deprecation")
  public void drawBitmap(
      int[] colors, int offset, int stride, float x, float y, int width, int height,
      boolean hasAlpha, Paint paint) {
    raster(c -> c.drawBitmap(colors, offset, stride, x, y, width, height, hasAlpha, paint));
  }

  @Override
  @SuppressWarnings("deprecation")
  public void drawBitmap(
      int[] colors, int offset, int stride, int x, int y, int width, int height, boolean hasAlpha,
      Paint paint) {
    raster(c -> c.drawBitmap(colors, offset, stride, x, y, width, height, hasAlpha, paint));
  }

  @Override
  public void drawBitmapMesh(
      Bitmap bitmap, int meshWidth, int meshHeight, float[] verts, int vertOffset, int[] colors,
      int colorOffset, Paint paint) {
    raster(
        c ->
            c.drawBitmapMesh(
                bitmap, meshWidth, meshHeight, verts, vertOffset, colors, colorOffset, paint));
  }

  @Override
  public void drawVertices(
      VertexMode mode, int vertexCount, float[] verts, int vertOffset, float[] texs, int texOffset,
      int[] colors, int colorOffset, short[] indices, int indexOffset, int indexCount,
      Paint paint) {
    raster(
        c ->
            c.drawVertices(
                mode, vertexCount, verts, vertOffset, texs, texOffset, colors, colorOffset,
                indices, indexOffset, indexCount, paint));
  }

  @Override
  public void drawPicture(Picture picture) {
    raster(c -> c.drawPicture(picture));
  }

  @Override
  public void drawPicture(Picture picture, RectF dst) {
    raster(c -> c.drawPicture(picture, dst));
  }

  @Override
  public void drawPicture(Picture picture, Rect dst) {
    raster(c -> c.drawPicture(picture, dst));
  }

  /** {@code NinePatch.draw}'s hidden {@code Canvas.drawPatch}, overridden by its signature. */
  public void drawPatch(NinePatch patch, Rect dst, Paint paint) {
    raster(c -> patch.draw(c, dst, paint));
  }

  /** {@code NinePatch.draw}'s hidden {@code Canvas.drawPatch}, overridden by its signature. */
  public void drawPatch(NinePatch patch, RectF dst, Paint paint) {
    Rect rounded = new Rect();
    dst.round(rounded);
    raster(c -> patch.draw(c, rounded, paint));
  }

  private void image(Bitmap bitmap, Rect src, RectF dst, Paint paint, Consumer<Canvas> pixels) {
    JSONObject p = paint == null ? new JSONObject() : DisplayLists.paint(paint, false);
    // An alpha-only bitmap is a mask of the paint's color, which an image op does not carry.
    if (p == null
        || bitmap.isRecycled()
        || bitmap.getConfig() == Bitmap.Config.HARDWARE
        || bitmap.getConfig() == Bitmap.Config.ALPHA_8) {
      raster(pixels);
      return;
    }
    draw(
        () ->
            op(
                "image",
                imageId(bitmap),
                src == null ? JSONObject.NULL : rect(new RectF(src)),
                rect(dst),
                p),
            pixels);
  }

  // -----------------------------------------------------------------------------------------------
  // Recording

  /**
   * The clip's pixels replaced with [color] (a {@code clear} when [clear]): an op, or under a clip
   * only pixels can carry, those pixels erased and then [color] drawn into them. The matrix does
   * not matter: the clip is filled whatever it is.
   */
  private void composite(int color, boolean clear) {
    if (unwalkable.isEmpty()) {
      drawn++;
      op("color", color, clear ? "clear" : "src");
    } else {
      raster(c -> c.drawColor(0xff000000), "erase");
      if (!clear && android.graphics.Color.alpha(color) != 0) {
        drawn--;
        raster(c -> c.drawColor(color), null);
      }
    }
    if (clear) redrawBeneath();
  }

  /** What lies beneath the window being drawn ({@link #beneath}), or null. */
  private Consumer<Canvas> beneath;

  private boolean redrawingBeneath;

  /**
   * [under] drawn again wherever the window being drawn clears its own pixels, at identity: what a
   * window clears shows what is beneath it (a {@code SurfaceView}'s surface, as Flutter's is), as
   * the window is a layer of its own on the device, where a frame has no layers and a clear
   * erases what is beneath too. Null once the window is drawn.
   */
  void beneath(Consumer<Canvas> under) {
    beneath = under;
  }

  private void redrawBeneath() {
    if (beneath == null || redrawingBeneath) return;
    redrawingBeneath = true;
    int saved = save();
    try {
      setMatrix(null);
      beneath.accept(this);
    } finally {
      restoreToCount(saved);
      redrawingBeneath = false;
    }
  }

  /** [bitmap]'s image id, the bitmap kept while a filtered layer may draw it again. */
  private int imageId(Bitmap bitmap) {
    int id = images.id(bitmap);
    // Its pixels as drawn, not the bitmap: the app may change it before the layer is restored. A
    // bitmap changed within the frame takes a new id, so one copy per id is enough.
    if (!filtered.isEmpty()) layerImages.computeIfAbsent(String.valueOf(id), key -> snapshot(bitmap));
    if (SoftwareRenderNodes.anyBackdrop()) {
      frameImages.computeIfAbsent(String.valueOf(id), key -> snapshot(bitmap));
    }
    return id;
  }

  /** [bitmap]'s pixels now, in a bitmap of their own a software canvas can draw. */
  private static Bitmap snapshot(Bitmap bitmap) {
    Bitmap.Config config = bitmap.getConfig();
    if (config == null
        || (android.os.Build.VERSION.SDK_INT >= 26 && config == Bitmap.Config.HARDWARE)) {
      config = Bitmap.Config.ARGB_8888;
    }
    Bitmap copy = bitmap.copy(config, false);
    return copy != null ? copy : bitmap;
  }

  /** A shape drawn with [paint]: as an op the frontend draws, or as pixels it cannot. */
  private void shape(Paint paint, Consumer<JSONObject> record, Consumer<Canvas> pixels) {
    JSONObject p = DisplayLists.paint(paint, false);
    if (p == null) {
      raster(pixels);
      return;
    }
    draw(() -> record.accept(p), pixels);
  }

  /**
   * Records a draw: [record] once the matrix is recorded, or [pixels] when this canvas's matrix
   * has perspective, which an affine frontend cannot draw.
   */
  private void draw(Runnable record, Consumer<Canvas> pixels) {
    drawn++;
    if (!unwalkable.isEmpty() && pixels != null) {
      drawn--;
      raster(pixels);
      return;
    }
    if (!syncMatrix()) {
      drawn--;
      raster(pixels);
      return;
    }
    record.run();
  }

  /**
   * A draw that does not go through this canvas's draw methods, recorded as its pixels: [pixels]
   * drawn onto a canvas with this one's matrix and clip. For what hands the canvas's native pointer
   * straight to native code, as {@code VectorDrawable.draw} does, which would otherwise draw into
   * the bitmap that only keeps this canvas's state.
   */
  public void drawPixels(Consumer<Canvas> pixels) {
    raster(pixels);
  }

  /** The call drawn here as pixels, the size of its clip bounds in device space. */
  private void raster(Consumer<Canvas> pixels) {
    raster(pixels, null);
  }

  /**
   * {@code node} drawn by the hardware renderer ({@link SoftwareRenderNodes}), as a raster under
   * the current clip and matrix: a node carries what ops cannot, such as a {@code RenderEffect}'s
   * blur.
   */
  void rasterRenderNode(android.graphics.RenderNode node) {
    if (SoftwareRenderNodes.hasBackdrop(node)) {
      rasterOverBackdrop(node);
      return;
    }
    raster(c -> SoftwareRenderNodes.draw(c, node));
  }

  /**
   * {@code node}, whose backdrop render effect (a frosted panel's blur) reads what is drawn behind
   * it: drawn by the hardware renderer over this frame's ops so far, replayed, and recorded as the
   * raster of its bounds. Drawn alone, it would have nothing to read.
   */
  private void rasterOverBackdrop(android.graphics.RenderNode node) {
    Bitmap backdrop = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    Canvas behind = new Canvas(backdrop);
    behind.setDensity(getDensity());
    int base = behind.getSaveCount();
    try {
      DisplayLists.replay(
          new JSONObject().put("ops", ops), behind, new java.util.HashMap<>(frameImages));
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
    // The frame so far is inside saves and layers this node is drawn in: a layer reaches the
    // bitmap only once it is restored.
    behind.restoreToCount(base);
    Matrix matrix = getMatrix();
    Bitmap drawn = SoftwareRenderNodes.render(node, matrix, width, height, backdrop);
    backdrop.recycle();
    if (drawn == null) return;
    Matrix toDevice = new Matrix();
    if (!matrix.invert(toDevice)) {
      drawn.recycle();
      return;
    }
    // The node's bounds where drawRenderNode put them: its position, after its own transform.
    android.graphics.RectF bounds =
        new android.graphics.RectF(0f, 0f, (float) node.getWidth(), (float) node.getHeight());
    Matrix own = new Matrix();
    node.getMatrix(own);
    own.mapRect(bounds);
    bounds.offset(node.getLeft(), node.getTop());
    save();
    clipRect(bounds);
    raster(
        c -> {
          // [c] draws in local space; [drawn] is in the device's.
          c.concat(toDevice);
          c.drawBitmap(drawn, 0f, 0f, null);
        });
    restore();
    drawn.recycle();
  }

  /** The layer whose shadow was last recorded, until its draw's second check ({@link #layerShadow}). */
  private Object shadowed;

  /** The window's light, for elevation shadows: read once. */
  private SoftwareRenderNodes.Light light;

  /**
   * Compose's [layer]'s elevation shadow, as a raster under the layer, as the hardware renderer
   * draws it around the layer's node: Compose draws a layer onto a software canvas without one.
   * Called at each of the two checks of the layer's draw ({@link SoftwareRenderNodes#layerHardware});
   * the first, before the layer's own transform, draws it.
   */
  void layerShadow(Object layer) {
    if (shadowed == layer) {
      shadowed = null;
      return;
    }
    shadowed = layer;
    RenderNode node = SoftwareRenderNodes.nodeOf(layer);
    if (node == null) return;
    android.graphics.Outline outline = SoftwareRenderNodes.outline(node);
    float z = node.getElevation() + node.getTranslationZ();
    if (outline == null || outline.isEmpty() || z <= 0f) return;
    // The shadow's reach: blurred and offset by up to a few times the caster's height.
    float reach = 4f * z + 8f;
    RectF device =
        new RectF(
            node.getLeft() + node.getTranslationX() - reach,
            node.getTop() + node.getTranslationY() - reach,
            node.getRight() + node.getTranslationX() + reach,
            node.getBottom() + node.getTranslationY() + 2f * reach);
    getMatrix().mapRect(device);
    Rect bounds = new Rect();
    device.roundOut(bounds);
    Rect clip = new Rect();
    if (!getClipBounds(clip)) return;
    RectF clipDevice = new RectF(clip);
    getMatrix().mapRect(clipDevice);
    Rect clipBounds = new Rect();
    clipDevice.roundOut(clipBounds);
    if (!bounds.intersect(clipBounds) || !bounds.intersect(0, 0, width, height)) return;
    if (light == null) {
      light =
          SoftwareRenderNodes.Light.of(
              org.robolectric.RuntimeEnvironment.getApplication().getResources());
    }
    Matrix matrix = new Matrix(getMatrix());
    matrix.postTranslate(-bounds.left, -bounds.top);
    Bitmap pixels;
    try {
      pixels =
          SoftwareRenderNodes.shadow(
              node,
              outline,
              matrix,
              bounds.width(),
              bounds.height(),
              width / 2f - bounds.left,
              light.y() - bounds.top,
              light);
    } catch (RuntimeException e) {
      return;
    }
    if (pixels == null) return;
    drawn++;
    rasterOp(pixels, bounds, null);
  }

  /**
   * [pixels] as a raster op; with [mode] {@code erase}, the pixels are a mask whose alpha erases
   * what is beneath them.
   */
  private void raster(Consumer<Canvas> pixels, String mode) {
    drawn++;
    if (pixels == null) return;
    Rect local = new Rect();
    if (!getClipBounds(local)) return;
    RectF device = new RectF(local);
    getMatrix().mapRect(device);
    Rect bounds = new Rect();
    device.roundOut(bounds);
    if (!bounds.intersect(0, 0, width, height)) return;
    Bitmap pixelsBitmap = Bitmap.createBitmap(bounds.width(), bounds.height(), Bitmap.Config.ARGB_8888);
    try {
      pixels.accept(placed(new Canvas(pixelsBitmap), bounds, local));
    } catch (IllegalArgumentException e) {
      if (!hardwareOnly(e)) throw e;
      // A RuntimeShader (AGSL) or another feature only the hardware renderer draws: the call drawn
      // again through a render node, as the device would draw it.
      pixelsBitmap.recycle();
      pixelsBitmap = hardwarePixels(pixels, bounds, local);
      if (pixelsBitmap == null) return;
    }
    rasterOp(pixelsBitmap, bounds, mode);
  }

  /** [pixelsBitmap], over [bounds] in device space, as a raster op; with [mode], drawn so. */
  private void rasterOp(Bitmap pixelsBitmap, Rect bounds, String mode) {
    rasters++;
    // Its pixels are an image, by their digest: an unchanged raster is sent once.
    int id = images.rasterId(pixelsBitmap);
    if (mode == null) {
      op("raster", bounds.left, bounds.top, bounds.width(), bounds.height(), id);
    } else {
      op("raster", bounds.left, bounds.top, bounds.width(), bounds.height(), id, mode);
    }
    boolean kept = false;
    if (!filtered.isEmpty()) {
      // A filtered layer's replay draws it from its id.
      kept = layerImages.putIfAbsent(String.valueOf(id), pixelsBitmap) == null;
    }
    if (SoftwareRenderNodes.anyBackdrop()) {
      kept |= frameImages.putIfAbsent(String.valueOf(id), pixelsBitmap) == null;
    }
    if (!kept) pixelsBitmap.recycle();
  }

  /** [canvas], a raster of [bounds] in device space, given this canvas's clip and matrix. */
  private <C extends Canvas> C placed(C canvas, Rect bounds, Rect local) {
    // Bitmaps drawn into it scale against the density this canvas has.
    canvas.setDensity(getDensity());
    canvas.translate(-bounds.left, -bounds.top);
    for (UnwalkableClip clip : unwalkable) {
      if (clip.out()) {
        canvas.clipOutPath(clip.path());
      } else {
        canvas.clipPath(clip.path());
      }
    }
    canvas.concat(getMatrix());
    canvas.clipRect(local);
    return canvas;
  }

  /** Whether [e] is a software canvas refusing what only a hardware canvas draws. */
  private static boolean hardwareOnly(IllegalArgumentException e) {
    String message = e.getMessage();
    return message != null && message.startsWith("Software rendering doesn't support");
  }

  /** [pixels] drawn by the hardware renderer ({@link SoftwareRenderNodes#render}) over [bounds]. */
  private Bitmap hardwarePixels(Consumer<Canvas> pixels, Rect bounds, Rect local) {
    RenderNode node = new RenderNode("DisplayListCanvas.raster");
    node.setPosition(0, 0, bounds.width(), bounds.height());
    RecordingCanvas recording = node.beginRecording(bounds.width(), bounds.height());
    try {
      pixels.accept(placed(recording, bounds, local));
    } finally {
      node.endRecording();
    }
    try {
      return SoftwareRenderNodes.render(node, new Matrix(), bounds.width(), bounds.height());
    } finally {
      node.discardDisplayList();
    }
  }

  /**
   * Records the canvas's matrix if it is not the one last recorded: false when it has
   * perspective.
   */
  private boolean syncMatrix() {
    Matrix matrix = getMatrix();
    float[] values = new float[9];
    matrix.getValues(values);
    if (values[Matrix.MPERSP_0] != 0f || values[Matrix.MPERSP_1] != 0f || values[Matrix.MPERSP_2] != 1f) {
      return false;
    }
    // A save this class did not see comes first, keeping the matrix it was made under.
    if (nested == 0) syncLevels();
    float[] last = recorded == null ? IDENTITY : recorded;
    if (Arrays.equals(values, last)) return true;
    recorded = values;
    // Canvas 2D's order: a, b (the x axis), c, d (the y axis), e, f (the translation).
    op(
        "matrix",
        values[Matrix.MSCALE_X],
        values[Matrix.MSKEW_Y],
        values[Matrix.MSKEW_X],
        values[Matrix.MSCALE_Y],
        values[Matrix.MTRANS_X],
        values[Matrix.MTRANS_Y]);
    return true;
  }

  private static final float[] IDENTITY = {1, 0, 0, 0, 1, 0, 0, 0, 1};

  private static float[] copy(float[] values) {
    return values == null ? null : values.clone();
  }

  private void op(String name, Object... args) {
    if (nested == 0) syncLevels();
    JSONArray op = new JSONArray().put(name);
    for (Object arg : args) op.put(arg instanceof Float ? DisplayLists.number((Float) arg) : arg);
    ops.put(op);
  }

  private static JSONArray rect(RectF rect) {
    return new JSONArray()
        .put(DisplayLists.number(rect.left))
        .put(DisplayLists.number(rect.top))
        .put(DisplayLists.number(rect.right))
        .put(DisplayLists.number(rect.bottom));
  }
}
