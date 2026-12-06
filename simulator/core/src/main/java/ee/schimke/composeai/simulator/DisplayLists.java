package ee.schimke.composeai.simulator;

import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.BlendMode;
import android.graphics.Canvas;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PathIterator;
import android.graphics.Point;
import android.graphics.PorterDuff;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.view.Display;
import android.view.View;
import java.io.ByteArrayOutputStream;
import java.util.Base64;
import java.util.HashMap;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Frames as display lists ({@code displaylist/1}): what the app drew, as drawing operations a
 * frontend draws again itself, rather than as pixels. A frame is a JSON object:
 *
 * <pre>
 * {"format": "displaylist/1", "width": 1080, "height": 2400,
 *  "images": {"3": {"width": 48, "height": 48, "png": "&lt;base64&gt;"}},   // new or changed
 *  "dropped": [2],                          // ids no later frame uses: forget them after this one
 *  "ops": [["matrix", 1, 0, 0, 1, 0, 63], ["rect", 0, 0, 1080, 147, {"c": -12627531}], …],
 *  "draws": 212, "rasters": 3}
 * </pre>
 *
 * Operations, each an array, its name first:
 *
 * <ul>
 *   <li>{@code save}, {@code restore}, {@code saveLayer bounds|null alpha};
 *   <li>{@code matrix a b c d e f}: the whole transform from here, in Canvas 2D's order;
 *   <li>{@code clipRect l t r b op} and {@code clipPath path op}, {@code op} {@code intersect} or
 *       {@code difference};
 *   <li>{@code color argb [mode]} ({@code clear}, {@code src}), {@code paint paint}, {@code rect l t
 *       r b paint}, {@code rrect l t r b rx ry paint}, {@code oval l t r b paint}, {@code arc l t r b
 *       start sweep useCenter paint}, {@code line x0 y0 x1 y1 paint}, {@code path path paint};
 *   <li>{@code text string x y paint ["ltr"|"rtl"]}: the frontend shapes and draws it with its own
 *       fonts, a run in its direction and order, text without one bidirectionally;
 *   <li>{@code image id src|null dst paint}: an image from the frame's (or an earlier frame's)
 *       {@code images};
 *   <li>{@code raster x y w h id ["erase"]}: a draw the format cannot describe, as its pixels, placed in
 *       device space (at identity) under the current clip. The pixels are an image of {@code
 *       images}, by its id: one whose pixels stay the same is sent once.
 * </ul>
 *
 * A {@code path} is {@code {"d": "M0 0L10 0Q…C…Z", "fill": "winding"|"evenOdd"}}: SVG path data, so
 * a browser's {@code Path2D} takes it as it is (conics become cubics). A {@code paint} is an object
 * of what differs from a default paint: {@code c} its ARGB color (a signed int), {@code s} {@code
 * stroke} or {@code fillStroke}, {@code w} stroke width, {@code cap}, {@code join}, {@code miter},
 * {@code aa}, {@code filter} (an image scaled smoothly, not by nearest pixel); for text, {@code
 * size}, {@code family} ({@code sans-serif}, {@code serif}, {@code monospace}), {@code weight},
 * {@code italic}, {@code align}, {@code scaleX}, {@code skewX}, {@code letterSpacing} (in ems),
 * {@code underline}, {@code strike}, {@code fakeBold}.
 */
public final class DisplayLists {

  public static final String FORMAT = "displaylist/1";

  private DisplayLists() {}

  /**
   * The bitmaps a frontend has been sent: each once, by id, and again only when its pixels change
   * ({@link Bitmap#getGenerationId}). Weak, so a bitmap the app drops is not kept for its id.
   */
  static final class Images {
    /** A bitmap's id, the generation its pixels were sent at, and the reference that holds it. */
    private static final class Entry {
      int id;
      int generation;
      final java.lang.ref.Reference<Bitmap> ref;

      Entry(int id, int generation, java.lang.ref.Reference<Bitmap> ref) {
        this.id = id;
        this.generation = generation;
        this.ref = ref;
      }
    }

    private final Map<Bitmap, Entry> ids = new WeakHashMap<>();
    /** Each bitmap's id, by a reference that is queued once the app no longer holds the bitmap. */
    private final Map<java.lang.ref.Reference<Bitmap>, Integer> held = new HashMap<>();
    /** Ids a bitmap changed away from within a frame, which no later frame uses. */
    private final java.util.List<Integer> superseded = new java.util.ArrayList<>();

    private final java.lang.ref.ReferenceQueue<Bitmap> collected =
        new java.lang.ref.ReferenceQueue<>();
    private JSONObject pending = new JSONObject();
    private int next = 1;

    /**
     * Each raster's id by its pixels' digest. Rasters are the recorder's own bitmaps, made again for
     * every frame: the same pixels are the same image, sent once.
     */
    private final Map<String, Integer> rasters = new HashMap<>();
    /** The raster ids drawn since the last [dropped]: the others no later frame uses. */
    private final java.util.Set<Integer> rastersDrawn = new java.util.HashSet<>();

    /**
     * [pixels]' id as a raster, its pixels pending when no earlier frame still held them. A raster
     * whose pixels change is another image, and the one no frame draws any more is dropped.
     */
    synchronized int rasterId(Bitmap pixels) {
      String digest = digest(pixels);
      Integer id = rasters.get(digest);
      if (id == null) {
        id = next++;
        rasters.put(digest, id);
        try {
          pending.put(
              String.valueOf(id),
              new JSONObject()
                  .put("width", pixels.getWidth())
                  .put("height", pixels.getHeight())
                  .put("png", png(pixels)));
        } catch (JSONException e) {
          throw new IllegalStateException(e);
        }
      }
      rastersDrawn.add(id);
      return id;
    }

    private static String digest(Bitmap pixels) {
      java.nio.ByteBuffer buffer = java.nio.ByteBuffer.allocate(pixels.getByteCount() + 8);
      buffer.putInt(pixels.getWidth()).putInt(pixels.getHeight());
      pixels.copyPixelsToBuffer(buffer);
      try {
        return Base64.getEncoder()
            .encodeToString(
                java.security.MessageDigest.getInstance("SHA-256").digest(buffer.array()));
      } catch (java.security.NoSuchAlgorithmException e) {
        throw new IllegalStateException(e);
      }
    }

    /**
     * [bitmap]'s id, its pixels pending when they are new to the frontend. A bitmap keeps its id
     * when its pixels change between frames, and its new pixels replace the old under it; changed
     * within a frame, it takes a new id, and the old one is dropped after the frame.
     */
    synchronized int id(Bitmap bitmap) {
      Entry known = ids.get(bitmap);
      int generation = bitmap.getGenerationId();
      if (known != null && known.generation == generation) return known.id;
      int id;
      if (known == null) {
        id = next++;
        java.lang.ref.Reference<Bitmap> ref = new java.lang.ref.WeakReference<>(bitmap, collected);
        held.put(ref, id);
        ids.put(bitmap, new Entry(id, generation, ref));
      } else {
        if (pending.has(String.valueOf(known.id))) {
          // Changed within the frame that sent its pixels: those draws keep them, under the old
          // id, and the new pixels take a new one.
          superseded.add(known.id);
          known.id = next++;
          held.put(known.ref, known.id);
        }
        id = known.id;
        known.generation = generation;
      }
      try {
        pending.put(
            String.valueOf(id),
            new JSONObject()
                .put("width", bitmap.getWidth())
                .put("height", bitmap.getHeight())
                .put("png", png(bitmap)));
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
      return id;
    }

    /** The images first used, or changed, since the last call. */
    synchronized JSONObject drain() {
      JSONObject drained = pending;
      pending = new JSONObject();
      return drained;
    }

    /**
     * The ids no later frame uses, since the last call: those of bitmaps the app no longer holds,
     * or that a bitmap changed away from within a frame.
     */
    synchronized JSONArray dropped() {
      JSONArray dropped = new JSONArray();
      for (int id : superseded) dropped.put(id);
      superseded.clear();
      // Rasters no frame since the last call drew: a later one with their pixels sends them again.
      for (java.util.Iterator<Integer> it = rasters.values().iterator(); it.hasNext(); ) {
        int id = it.next();
        if (!rastersDrawn.contains(id)) {
          dropped.put(id);
          it.remove();
        }
      }
      rastersDrawn.clear();
      for (java.lang.ref.Reference<? extends Bitmap> ref; (ref = collected.poll()) != null; ) {
        Integer id = held.remove(ref);
        if (id != null) dropped.put(id);
      }
      return dropped;
    }
  }

  /** Each display's images, as its frontend has them. */
  private static final Map<Integer, Images> displays = new HashMap<>();

  /**
   * Display [id]'s frame: its windows, as {@link Displays#capture} composes them. With [reset], every
   * image is sent again (a frontend that lost what it had).
   */
  public static JSONObject recordDisplay(int id, boolean reset) throws Exception {
    Images images;
    synchronized (displays) {
      images = reset ? null : displays.get(id);
      if (images == null) {
        images = new Images();
        displays.put(id, images);
      }
    }
    Display display =
        org.robolectric.RuntimeEnvironment.getApplication()
            .getSystemService(DisplayManager.class)
            .getDisplay(id);
    if (display == null) throw new IllegalArgumentException("no display " + id);
    Point size = new Point();
    display.getRealSize(size);
    DisplayListCanvas canvas = new DisplayListCanvas(size.x, size.y, images);
    Displays.drawInto(id, canvas);
    return frame(canvas, size.x, size.y, images);
  }

  /** [view] drawn as a frame of its own size, its images all in it. */
  public static JSONObject record(View view) {
    Images images = new Images();
    DisplayListCanvas canvas = new DisplayListCanvas(view.getWidth(), view.getHeight(), images);
    view.draw(canvas);
    return frame(canvas, view.getWidth(), view.getHeight(), images);
  }

  static JSONObject frame(DisplayListCanvas canvas, int width, int height, Images images) {
    try {
      JSONObject frame =
          new JSONObject()
              .put("format", FORMAT)
              .put("width", width)
              .put("height", height)
              .put("images", images.drain())
              .put("ops", canvas.ops())
              .put("draws", canvas.draws())
              .put("rasters", canvas.rasters());
      JSONArray dropped = images.dropped();
      if (dropped.length() > 0) frame.put("dropped", dropped);
      return frame;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  // -----------------------------------------------------------------------------------------------
  // Encoding

  /**
   * [paint] as a display list's paint, or null when it has what the format cannot describe (a
   * shader, a color or mask filter, a path effect, a blend mode other than source-over, a shadow):
   * that draw is then recorded as its pixels.
   */
  static JSONObject paint(Paint paint, boolean text) {
    JSONObject out = new JSONObject();
    if (paint == null) return out;
    if (paint.getShader() != null
        || paint.getColorFilter() != null
        || paint.getMaskFilter() != null
        || paint.getPathEffect() != null) {
      return null;
    }
    if (Build.VERSION.SDK_INT >= 29) {
      BlendMode blend = paint.getBlendMode();
      if (blend != null && blend != BlendMode.SRC_OVER) return null;
      if (paint.getShadowLayerRadius() > 0f) return null;
    } else if (paint.getXfermode() != null) {
      return null;
    }
    try {
      out.put("c", paint.getColor());
      Paint.Style style = paint.getStyle();
      if (style != Paint.Style.FILL) {
        out.put("s", style == Paint.Style.STROKE ? "stroke" : "fillStroke");
        out.put("w", number(paint.getStrokeWidth()));
        if (paint.getStrokeCap() != Paint.Cap.BUTT) {
          out.put("cap", paint.getStrokeCap().name().toLowerCase(Locale.ROOT));
        }
        if (paint.getStrokeJoin() != Paint.Join.MITER) {
          out.put("join", paint.getStrokeJoin().name().toLowerCase(Locale.ROOT));
        }
        if (paint.getStrokeMiter() != 4f) out.put("miter", number(paint.getStrokeMiter()));
      }
      if (paint.isAntiAlias()) out.put("aa", true);
      if (paint.isFilterBitmap()) out.put("filter", true);
      if (!text) return out;
      out.put("size", number(paint.getTextSize()));
      Typeface typeface = paint.getTypeface();
      out.put("family", family(typeface));
      int weight =
          typeface == null
              ? 400
              : Build.VERSION.SDK_INT >= 28
                  ? typeface.getWeight()
                  : typeface.isBold() ? 700 : 400;
      if (weight != 400) out.put("weight", weight);
      if (typeface != null && typeface.isItalic()) out.put("italic", true);
      if (paint.getTextAlign() != Paint.Align.LEFT) {
        out.put("align", paint.getTextAlign().name().toLowerCase(Locale.ROOT));
      }
      if (paint.getTextScaleX() != 1f) out.put("scaleX", number(paint.getTextScaleX()));
      if (paint.getTextSkewX() != 0f) out.put("skewX", number(paint.getTextSkewX()));
      if (paint.getLetterSpacing() != 0f) {
        out.put("letterSpacing", number(paint.getLetterSpacing()));
      }
      if (paint.isUnderlineText()) out.put("underline", true);
      if (paint.isStrikeThruText()) out.put("strike", true);
      if (paint.isFakeBoldText()) out.put("fakeBold", true);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  private static String family(Typeface typeface) {
    if (typeface == null) return "sans-serif";
    if (typeface.equals(Typeface.MONOSPACE)) return "monospace";
    if (typeface.equals(Typeface.SERIF)) return "serif";
    return "sans-serif";
  }

  /**
   * [path] as SVG path data and its fill, or null where this platform cannot walk a path ({@code
   * PathIterator}, API 34). A conic becomes the cubic that matches it (exactly for a circle's
   * quarter, as Canvas 2D draws arcs).
   */
  static JSONObject path(Path path) {
    if (Build.VERSION.SDK_INT < 34) return null;
    StringBuilder d = new StringBuilder();
    try {
      PathIterator iterator = path.getPathIterator();
      while (iterator.hasNext()) {
        PathIterator.Segment segment = iterator.next();
        float[] p = segment.getPoints();
        switch (segment.getVerb()) {
          case PathIterator.VERB_MOVE:
            d.append('M').append(fmt(p[0])).append(' ').append(fmt(p[1]));
            break;
          case PathIterator.VERB_LINE:
            d.append('L').append(fmt(p[2])).append(' ').append(fmt(p[3]));
            break;
          case PathIterator.VERB_QUAD:
            d.append('Q');
            points(d, p, 2, 4);
            break;
          case PathIterator.VERB_CONIC:
            {
              float w = segment.getConicWeight();
              float k = 4f / 3f * w / (1f + w);
              d.append('C')
                  .append(fmt(p[0] + k * (p[2] - p[0])))
                  .append(' ')
                  .append(fmt(p[1] + k * (p[3] - p[1])))
                  .append(' ')
                  .append(fmt(p[4] + k * (p[2] - p[4])))
                  .append(' ')
                  .append(fmt(p[5] + k * (p[3] - p[5])))
                  .append(' ')
                  .append(fmt(p[4]))
                  .append(' ')
                  .append(fmt(p[5]));
              break;
            }
          case PathIterator.VERB_CUBIC:
            d.append('C');
            points(d, p, 2, 6);
            break;
          case PathIterator.VERB_CLOSE:
            d.append('Z');
            break;
          default:
            break;
        }
      }
    } catch (RuntimeException | LinkageError e) {
      return null;
    }
    Path.FillType fill = path.getFillType();
    try {
      JSONObject out =
          new JSONObject()
              .put("d", d.toString())
              .put(
                  "fill",
                  fill == Path.FillType.EVEN_ODD || fill == Path.FillType.INVERSE_EVEN_ODD
                      ? "evenOdd"
                      : "winding");
      if (path.isInverseFillType()) out.put("inverse", true);
      return out;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static void points(StringBuilder d, float[] p, int from, int count) {
    for (int i = 0; i < count; i++) {
      if (i > 0) d.append(' ');
      d.append(fmt(p[from + i]));
    }
  }

  /** A coordinate, to a thousandth, as short as it reads. */
  private static String fmt(float value) {
    float rounded = Math.round(value * 1000f) / 1000f;
    if (rounded == (long) rounded) return Long.toString((long) rounded);
    return new java.math.BigDecimal(Float.toString(rounded)).stripTrailingZeros().toPlainString();
  }

  /** A float as JSON has it: a number, to a thousandth; a non-finite one as its name. */
  static Object number(float value) {
    if (Float.isNaN(value) || Float.isInfinite(value)) return Float.toString(value);
    float rounded = Math.round(value * 1000f) / 1000f;
    if (rounded == (int) rounded) return (int) rounded;
    return (double) rounded;
  }

  static String png(Bitmap bitmap) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, out);
    return Base64.getEncoder().encodeToString(out.toByteArray());
  }

  // -----------------------------------------------------------------------------------------------
  // Replay: the reference frontend, drawing a frame onto an Android canvas

  /**
   * Draws [frame] onto [canvas], its images kept in [images] across frames. The reference renderer:
   * every other frontend should draw what this one does.
   */
  public static void replay(JSONObject frame, Canvas canvas, Map<String, Bitmap> images)
      throws JSONException {
    JSONObject sent = frame.optJSONObject("images");
    if (sent != null) {
      for (java.util.Iterator<String> it = sent.keys(); it.hasNext(); ) {
        String id = it.next();
        byte[] png = Base64.getDecoder().decode(sent.getJSONObject(id).getString("png"));
        images.put(id, BitmapFactory.decodeByteArray(png, 0, png.length));
      }
    }
    Matrix base = canvas.getMatrix();
    JSONArray ops = frame.getJSONArray("ops");
    for (int i = 0; i < ops.length(); i++) {
      JSONArray op = ops.getJSONArray(i);
      switch (op.getString(0)) {
        case "save":
          canvas.save();
          break;
        case "saveLayer":
          {
            JSONArray b = op.optJSONArray(1);
            canvas.saveLayerAlpha(b == null ? null : rectOf(b), op.getInt(2));
            break;
          }
        case "restore":
          canvas.restore();
          break;
        case "matrix":
          {
            Matrix affine = new Matrix();
            affine.setValues(
                new float[] {
                  f(op, 1), f(op, 3), f(op, 5), f(op, 2), f(op, 4), f(op, 6), 0f, 0f, 1f
                });
            Matrix m = new Matrix(base);
            m.preConcat(affine);
            canvas.setMatrix(m);
            break;
          }
        case "clipRect":
          if ("difference".equals(op.getString(5))) {
            canvas.clipOutRect(f(op, 1), f(op, 2), f(op, 3), f(op, 4));
          } else if ("intersect".equals(op.getString(5))) {
            canvas.clipRect(f(op, 1), f(op, 2), f(op, 3), f(op, 4));
          }
          break;
        case "clipPath":
          if ("difference".equals(op.getString(2))) {
            canvas.clipOutPath(pathOf(op.getJSONObject(1)));
          } else if ("intersect".equals(op.getString(2))) {
            canvas.clipPath(pathOf(op.getJSONObject(1)));
          }
          break;
        case "color":
          {
            String mode = op.optString(2, "");
            if (mode.equals("clear")) {
              canvas.drawColor(0, PorterDuff.Mode.CLEAR);
            } else if (mode.equals("src")) {
              canvas.drawColor(op.getInt(1), PorterDuff.Mode.SRC);
            } else {
              canvas.drawColor(op.getInt(1));
            }
            break;
          }
        case "paint":
          canvas.drawPaint(paintOf(op.getJSONObject(1)));
          break;
        case "rect":
          canvas.drawRect(f(op, 1), f(op, 2), f(op, 3), f(op, 4), paintOf(op.getJSONObject(5)));
          break;
        case "rrect":
          canvas.drawRoundRect(
              f(op, 1), f(op, 2), f(op, 3), f(op, 4), f(op, 5), f(op, 6),
              paintOf(op.getJSONObject(7)));
          break;
        case "oval":
          canvas.drawOval(f(op, 1), f(op, 2), f(op, 3), f(op, 4), paintOf(op.getJSONObject(5)));
          break;
        case "arc":
          canvas.drawArc(
              f(op, 1), f(op, 2), f(op, 3), f(op, 4), f(op, 5), f(op, 6), op.getBoolean(7),
              paintOf(op.getJSONObject(8)));
          break;
        case "line":
          canvas.drawLine(f(op, 1), f(op, 2), f(op, 3), f(op, 4), paintOf(op.getJSONObject(5)));
          break;
        case "path":
          canvas.drawPath(pathOf(op.getJSONObject(1)), paintOf(op.getJSONObject(2)));
          break;
        case "text":
          {
            String text = op.getString(1);
            Paint paint = paintOf(op.getJSONObject(4));
            String direction = op.optString(5, null);
            if (direction == null) {
              // Plain text: laid out bidirectionally.
              canvas.drawText(text, f(op, 2), f(op, 3), paint);
            } else {
              canvas.drawTextRun(
                  text, 0, text.length(), 0, text.length(), f(op, 2), f(op, 3),
                  "rtl".equals(direction), paint);
            }
            break;
          }
        case "image":
          {
            Bitmap bitmap = images.get(String.valueOf(op.get(1)));
            if (bitmap == null) break;
            JSONArray src = op.optJSONArray(2);
            canvas.drawBitmap(
                bitmap,
                src == null
                    ? null
                    : new android.graphics.Rect(
                        Math.round(f(src, 0)),
                        Math.round(f(src, 1)),
                        Math.round(f(src, 2)),
                        Math.round(f(src, 3))),
                rectOf(op.getJSONArray(3)),
                paintOf(op.getJSONObject(4)));
            break;
          }
        case "raster":
          {
            // Its pixels are an image, sent with this frame or an earlier one.
            Bitmap pixels = images.get(String.valueOf(op.getInt(5)));
            if (pixels == null) break;
            canvas.save();
            canvas.setMatrix(base);
            Paint erase = null;
            if ("erase".equals(op.optString(6))) {
              // A mask: its alpha erases what is beneath it.
              erase = new Paint();
              erase.setXfermode(
                  new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.DST_OUT));
            }
            // Device pixels, at their recorded size whatever the canvas's density.
            canvas.drawBitmap(
                pixels,
                null,
                new RectF(
                    f(op, 1), f(op, 2), f(op, 1) + pixels.getWidth(), f(op, 2) + pixels.getHeight()),
                erase);
            canvas.restore();
            break;
          }
        default:
          // An operation from a later format: skipped, as a frontend skips what it does not know.
          break;
      }
    }
    // Images no later frame uses.
    JSONArray dropped = frame.optJSONArray("dropped");
    if (dropped != null) {
      for (int i = 0; i < dropped.length(); i++) images.remove(String.valueOf(dropped.get(i)));
    }
  }

  private static float f(JSONArray array, int index) throws JSONException {
    Object value = array.get(index);
    if (value instanceof Number) return ((Number) value).floatValue();
    return Float.parseFloat(String.valueOf(value));
  }

  private static RectF rectOf(JSONArray b) throws JSONException {
    return new RectF(f(b, 0), f(b, 1), f(b, 2), f(b, 3));
  }

  static Paint paintOf(JSONObject p) {
    Paint paint = new Paint();
    paint.setColor(p.optInt("c", 0xff000000));
    String style = p.optString("s", "fill");
    paint.setStyle(
        style.equals("stroke")
            ? Paint.Style.STROKE
            : style.equals("fillStroke") ? Paint.Style.FILL_AND_STROKE : Paint.Style.FILL);
    paint.setStrokeWidth((float) p.optDouble("w", 0));
    paint.setStrokeCap(Paint.Cap.valueOf(p.optString("cap", "butt").toUpperCase(Locale.ROOT)));
    paint.setStrokeJoin(Paint.Join.valueOf(p.optString("join", "miter").toUpperCase(Locale.ROOT)));
    paint.setStrokeMiter((float) p.optDouble("miter", 4));
    paint.setAntiAlias(p.optBoolean("aa", false));
    paint.setFilterBitmap(p.optBoolean("filter", false));
    if (p.has("size")) {
      paint.setTextSize((float) p.optDouble("size"));
      Typeface family =
          switch (p.optString("family", "sans-serif")) {
            case "monospace" -> Typeface.MONOSPACE;
            case "serif" -> Typeface.SERIF;
            default -> Typeface.SANS_SERIF;
          };
      paint.setTypeface(Typeface.create(family, p.optInt("weight", 400), p.optBoolean("italic")));
      paint.setTextAlign(Paint.Align.valueOf(p.optString("align", "left").toUpperCase(Locale.ROOT)));
      paint.setTextScaleX((float) p.optDouble("scaleX", 1));
      paint.setTextSkewX((float) p.optDouble("skewX", 0));
      paint.setLetterSpacing((float) p.optDouble("letterSpacing", 0));
      paint.setUnderlineText(p.optBoolean("underline"));
      paint.setStrikeThruText(p.optBoolean("strike"));
      paint.setFakeBoldText(p.optBoolean("fakeBold"));
    }
    return paint;
  }

  /** A path from its SVG data ({@code M L Q C Z}, absolute, as {@link #path} writes it). */
  static Path pathOf(JSONObject json) {
    Path path = new Path();
    path.setFillType(
        "evenOdd".equals(json.optString("fill")) ? Path.FillType.EVEN_ODD : Path.FillType.WINDING);
    String d = json.optString("d");
    java.util.regex.Matcher m =
        java.util.regex.Pattern.compile("([MLQCZ])|(-?[0-9]*\\.?[0-9]+(?:[eE][-+]?[0-9]+)?)")
            .matcher(d);
    char verb = 0;
    float[] n = new float[6];
    int count = 0;
    while (m.find()) {
      if (m.group(1) != null) {
        verb = m.group(1).charAt(0);
        count = 0;
        if (verb == 'Z') path.close();
        continue;
      }
      n[count++] = Float.parseFloat(m.group(2));
      switch (verb) {
        case 'M':
          if (count == 2) {
            path.moveTo(n[0], n[1]);
            count = 0;
          }
          break;
        case 'L':
          if (count == 2) {
            path.lineTo(n[0], n[1]);
            count = 0;
          }
          break;
        case 'Q':
          if (count == 4) {
            path.quadTo(n[0], n[1], n[2], n[3]);
            count = 0;
          }
          break;
        case 'C':
          if (count == 6) {
            path.cubicTo(n[0], n[1], n[2], n[3], n[4], n[5]);
            count = 0;
          }
          break;
        default:
          count = 0;
      }
    }
    return path;
  }
}
