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
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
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
 * {@code underline}, {@code strike}, {@code fakeBold}, {@code font} (an app's own font: the digest
 * of a file in the frame's {@code fonts}, each sent once per stream as Base64), {@code google} (a
 * Google Fonts family the app downloaded, by name, in place of {@code font}: a frontend fetches it
 * from the host's cache); letter-spaced text
 * in a face the frontend has also has {@code advances}, each UTF-16 char's advance with the spacing
 * (0 for the rest of its cluster).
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

    private static final java.util.concurrent.atomic.AtomicLong STREAMS =
        new java.util.concurrent.atomic.AtomicLong();

    /**
     * These images' frames: a stream of its own, numbered from 1, so a reader sees a frame it did not
     * get (another reader of the display took it, with the images it sent) by a gap.
     */
    final long stream = STREAMS.incrementAndGet();

    private int seq;

    synchronized int nextSeq() {
      return ++seq;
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

    /** The fonts this stream has sent, by digest. */
    private final java.util.Set<String> fontsSent = new java.util.HashSet<>();

    private JSONObject pendingFonts = new JSONObject();

    /** [file]'s digest, its bytes pending when this stream has not sent them yet. */
    synchronized String font(FontFile file) {
      if (fontsSent.add(file.digest)) {
        try {
          pendingFonts.put(file.digest, Base64.getEncoder().encodeToString(file.bytes));
        } catch (JSONException e) {
          throw new IllegalStateException(e);
        }
      }
      return file.digest;
    }

    /** The fonts first used since the last call. */
    synchronized JSONObject drainFonts() {
      JSONObject drained = pendingFonts;
      pendingFonts = new JSONObject();
      return drained;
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
    return recordDisplay(id, reset, false);
  }

  /**
   * Display [id]'s frame. With [whole], a frame of its own: every image in it, and the display's
   * images, as its frontend has them, left as they were (a capture to keep, not the next frame).
   */
  public static JSONObject recordDisplay(int id, boolean reset, boolean whole) throws Exception {
    Images images;
    if (whole) {
      images = new Images();
    } else {
      synchronized (displays) {
        images = reset ? null : displays.get(id);
        if (images == null) {
          images = new Images();
          displays.put(id, images);
        }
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
              .put("stream", images.stream)
              .put("seq", images.nextSeq())
              .put("images", images.drain())
              .put("ops", canvas.ops())
              .put("draws", canvas.draws())
              .put("rasters", canvas.rasters());
      JSONArray dropped = images.dropped();
      if (dropped.length() > 0) frame.put("dropped", dropped);
      JSONObject fonts = images.drainFonts();
      if (fonts.length() > 0) frame.put("fonts", fonts);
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
    // A gradient the frontend draws itself; any other shader is pixels. Text and hairlines are
    // drawn in another space than the gradient's, so theirs stay pixels too.
    JSONObject gradient = null;
    if (paint.getShader() != null) {
      boolean hairline = paint.getStyle() != Paint.Style.FILL && paint.getStrokeWidth() == 0f;
      if (text || hairline) return null;
      gradient = gradient(paint.getShader());
      if (gradient == null) return null;
    }
    if (paint.getColorFilter() != null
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
      // With a gradient, the color's alpha alone counts, as on Android.
      out.put("c", paint.getColor());
      if (gradient != null) out.put("shader", gradient);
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
    String family = systemFamily(typeface);
    return family != null ? family : "sans-serif";
  }

  /** Each typeface's system family, as {@link #systemFamily} found it; "" for an app's own. */
  private static final Map<Typeface, String> SYSTEM_FAMILIES =
      Collections.synchronizedMap(new WeakHashMap<>());

  private static final String FACE_SAMPLE = "Hamburgefonstiv 0123456789";

  private static final String[] SYSTEM_FAMILY_NAMES = {"sans-serif", "serif", "monospace"};

  /**
   * The system family whose face [typeface] is, at its weight and style: {@code sans-serif},
   * {@code serif} or {@code monospace}, the one whose widths for a sample text are its own; null
   * for any other face, such as an app's own font, which a frontend has no face for.
   */
  static String systemFamily(Typeface typeface) {
    if (typeface == null) return "sans-serif";
    String found =
        SYSTEM_FAMILIES.computeIfAbsent(
            typeface,
            face -> {
              float[] own = sampleWidths(face);
              int weight =
                  Build.VERSION.SDK_INT >= 28 ? face.getWeight() : face.isBold() ? 700 : 400;
              for (String name : SYSTEM_FAMILY_NAMES) {
                Typeface base = Typeface.create(name, Typeface.NORMAL);
                Typeface system =
                    Build.VERSION.SDK_INT >= 28
                        ? Typeface.create(base, weight, face.isItalic())
                        : Typeface.create(base, face.getStyle());
                if (Arrays.equals(own, sampleWidths(system))) return name;
              }
              return "";
            });
    return found.isEmpty() ? null : found;
  }

  /** A font file an app's text is drawn in: its bytes and their digest, which names it. */
  static final class FontFile {
    final String digest;
    final byte[] bytes;

    FontFile(String digest, byte[] bytes) {
      this.digest = digest;
      this.bytes = bytes;
    }
  }

  /** Each app face's file, as {@link #fontFile} found it. */
  private static final Map<Typeface, FontFile> FONT_FILES =
      Collections.synchronizedMap(new WeakHashMap<>());

  /** Each font file's face, by digest: a layer replayed here draws its text in it again. */
  private static final Map<String, java.lang.ref.WeakReference<Typeface>> FACES =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * The file [typeface] draws text from: the font its sample text is shaped with, read whole. Null
   * where this platform cannot say (before API 31), for a face from a collection's later member,
   * or where the font has no readable buffer.
   */
  static FontFile fontFile(Typeface typeface) {
    if (Build.VERSION.SDK_INT < 31) return null;
    FontFile found =
        FONT_FILES.computeIfAbsent(
            typeface,
            face -> {
              try {
                Paint paint = new Paint();
                paint.setTypeface(face);
                paint.setTextSize(100f);
                android.graphics.text.PositionedGlyphs glyphs =
                    android.graphics.text.TextRunShaper.shapeTextRun(
                        FACE_SAMPLE, 0, FACE_SAMPLE.length(), 0, FACE_SAMPLE.length(), 0f, 0f,
                        false, paint);
                if (glyphs.glyphCount() == 0) return new FontFile("", new byte[0]);
                android.graphics.fonts.Font font = glyphs.getFont(0);
                java.nio.ByteBuffer buffer = font.getBuffer();
                if (font.getTtcIndex() != 0 || buffer == null) {
                  return new FontFile("", new byte[0]);
                }
                java.nio.ByteBuffer all = buffer.duplicate();
                all.rewind();
                byte[] bytes = new byte[all.remaining()];
                all.get(bytes);
                String digest = FontDigest.of(bytes);
                FACES.put(digest, new java.lang.ref.WeakReference<>(face));
                return new FontFile(digest, bytes);
              } catch (RuntimeException e) {
                return new FontFile("", new byte[0]);
              }
            });
    return found.digest.isEmpty() ? null : found;
  }

  /**
   * The faces of text that names a Google Fonts family, by {@link #googleKey}: a layer replayed
   * here draws that text in the face the app drew it in again.
   */
  private static final Map<String, java.lang.ref.WeakReference<Typeface>> GOOGLE_FACES =
      new java.util.concurrent.ConcurrentHashMap<>();

  static String googleKey(String family, int weight, boolean italic) {
    return family + "|" + weight + (italic ? "i" : "");
  }

  /** Keeps [face] as the one text naming [family] at [weight] and [italic] replays in. */
  static void googleFace(String family, int weight, boolean italic, Typeface face) {
    GOOGLE_FACES.put(googleKey(family, weight, italic), new java.lang.ref.WeakReference<>(face));
  }

  private static float[] sampleWidths(Typeface typeface) {
    Paint paint = new Paint();
    paint.setTypeface(typeface);
    paint.setTextSize(100f);
    float[] widths = new float[FACE_SAMPLE.length()];
    paint.getTextWidths(FACE_SAMPLE, widths);
    return widths;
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
  /**
   * [shader] as a gradient the frontend draws itself, or null when it is pixels. Canvas 2D's
   * gradients clamp and take no matrix, so only a clamped linear, radial (two-point conical) or
   * sweep gradient qualifies, under a local matrix that keeps circles round (rotation, uniform
   * scale, translation): its points are given in the draw's own space.
   *
   * <pre>
   * {"t": "linear", "p": [x0, y0, x1, y1], "colors": [argb…], "stops": [0…1]?}
   * {"t": "radial", "p": [x0, y0, r0, x1, y1, r1], …}  // from the start circle to the end one
   * {"t": "sweep", "p": [cx, cy, start], …}             // start in radians, clockwise from +x
   * </pre>
   */
  static JSONObject gradient(android.graphics.Shader shader) {
    try {
      Matrix local = new Matrix();
      shader.getLocalMatrix(local);
      float[] m = new float[9];
      local.getValues(m);
      if (m[Matrix.MPERSP_0] != 0f || m[Matrix.MPERSP_1] != 0f || m[Matrix.MPERSP_2] != 1f) {
        return null;
      }
      float a = m[Matrix.MSCALE_X];
      float b = m[Matrix.MSKEW_Y];
      if (Math.abs(a - m[Matrix.MSCALE_Y]) > 1e-4f || Math.abs(b + m[Matrix.MSKEW_X]) > 1e-4f) {
        return null;
      }
      float scale = (float) Math.hypot(a, b);
      if (scale == 0f) return null;
      JSONArray points = new JSONArray();
      String type;
      if (shader instanceof android.graphics.LinearGradient) {
        if (!clamps(shader)) return null;
        float[] p = {
          field(shader, "mX0"), field(shader, "mY0"), field(shader, "mX1"), field(shader, "mY1")
        };
        local.mapPoints(p);
        // Canvas 2D draws a gradient of no length as nothing; Android does not.
        if (p[0] == p[2] && p[1] == p[3]) return null;
        for (float v : p) points.put(number(v));
        type = "linear";
      } else if (shader instanceof android.graphics.RadialGradient) {
        if (!clamps(shader)) return null;
        float[] center = {field(shader, "mX"), field(shader, "mY")};
        float radius = field(shader, "mRadius");
        // API 31's two-point conical form starts from a focal circle; before it, from the center.
        float[] focal = center.clone();
        float focalRadius = 0f;
        try {
          focal = new float[] {field(shader, "mFocalX"), field(shader, "mFocalY")};
          focalRadius = field(shader, "mFocalRadius");
        } catch (RuntimeException older) {
          // No focal circle on this API level.
        }
        local.mapPoints(center);
        local.mapPoints(focal);
        if (focal[0] == center[0] && focal[1] == center[1] && focalRadius == radius) return null;
        points
            .put(number(focal[0]))
            .put(number(focal[1]))
            .put(number(focalRadius * scale))
            .put(number(center[0]))
            .put(number(center[1]))
            .put(number(radius * scale));
        type = "radial";
      } else if (shader instanceof android.graphics.SweepGradient) {
        float[] center = {field(shader, "mCx"), field(shader, "mCy")};
        local.mapPoints(center);
        points
            .put(number(center[0]))
            .put(number(center[1]))
            .put(number((float) Math.atan2(b, a)));
        type = "sweep";
      } else {
        return null;
      }
      int[] colors = colors(shader);
      if (colors == null || colors.length == 0) return null;
      JSONArray argb = new JSONArray();
      for (int color : colors) argb.put(color);
      JSONObject out = new JSONObject().put("t", type).put("p", points).put("colors", argb);
      float[] positions = org.robolectric.util.ReflectionHelpers.getField(shader, "mPositions");
      if (positions != null) {
        if (positions.length != colors.length) return null;
        // Pinned into [0, 1] and never back, as Skia takes them.
        JSONArray stops = new JSONArray();
        float last = 0f;
        for (float position : positions) {
          last = Math.max(last, Math.min(1f, Math.max(0f, position)));
          stops.put(number(last));
        }
        out.put("stops", stops);
      }
      return out;
    } catch (JSONException | RuntimeException e) {
      return null;
    }
  }

  /** Whether [shader] clamps past its ends, as Canvas 2D's gradients do. */
  private static boolean clamps(android.graphics.Shader shader) {
    Object tile = org.robolectric.util.ReflectionHelpers.getField(shader, "mTileMode");
    return tile == android.graphics.Shader.TileMode.CLAMP;
  }

  private static float field(Object owner, String name) {
    Object value = org.robolectric.util.ReflectionHelpers.getField(owner, name);
    return (Float) value;
  }

  /** [shader]'s colors as ARGB, however its constructor took them. */
  private static int[] colors(android.graphics.Shader shader) {
    long[] longs = org.robolectric.util.ReflectionHelpers.getField(shader, "mColorLongs");
    if (longs != null) {
      int[] colors = new int[longs.length];
      for (int i = 0; i < longs.length; i++) colors[i] = android.graphics.Color.toArgb(longs[i]);
      return colors;
    }
    int[] ints = org.robolectric.util.ReflectionHelpers.getField(shader, "mColors");
    if (ints != null) return ints;
    if (shader instanceof android.graphics.RadialGradient) {
      return new int[] {
        org.robolectric.util.ReflectionHelpers.<Integer>getField(shader, "mCenterColor"),
        org.robolectric.util.ReflectionHelpers.<Integer>getField(shader, "mEdgeColor")
      };
    }
    return new int[] {
      org.robolectric.util.ReflectionHelpers.<Integer>getField(shader, "mColor0"),
      org.robolectric.util.ReflectionHelpers.<Integer>getField(shader, "mColor1")
    };
  }

  /** The shader [gradient] describes, for {@link #replay}. */
  static android.graphics.Shader shaderOf(JSONObject gradient) {
    try {
      JSONArray p = gradient.getJSONArray("p");
      JSONArray list = gradient.getJSONArray("colors");
      int[] colors = new int[list.length()];
      for (int i = 0; i < colors.length; i++) colors[i] = list.getInt(i);
      JSONArray stopList = gradient.optJSONArray("stops");
      float[] stops = null;
      if (stopList != null) {
        stops = new float[stopList.length()];
        for (int i = 0; i < stops.length; i++) stops[i] = (float) stopList.getDouble(i);
      }
      // One color is that color everywhere; the constructors want two.
      if (colors.length == 1) {
        colors = new int[] {colors[0], colors[0]};
        stops = null;
      }
      android.graphics.Shader.TileMode clamp = android.graphics.Shader.TileMode.CLAMP;
      switch (gradient.getString("t")) {
        case "linear":
          return new android.graphics.LinearGradient(
              f(p, 0), f(p, 1), f(p, 2), f(p, 3), colors, stops, clamp);
        case "radial":
          {
            boolean centered = f(p, 0) == f(p, 3) && f(p, 1) == f(p, 4) && f(p, 2) == 0f;
            if (centered || Build.VERSION.SDK_INT < 31) {
              return new android.graphics.RadialGradient(
                  f(p, 3), f(p, 4), f(p, 5), colors, stops, clamp);
            }
            long[] packed = new long[colors.length];
            for (int i = 0; i < colors.length; i++) {
              packed[i] = android.graphics.Color.pack(colors[i]);
            }
            return new android.graphics.RadialGradient(
                f(p, 0), f(p, 1), f(p, 2), f(p, 3), f(p, 4), f(p, 5), packed, stops, clamp);
          }
        case "sweep":
          {
            android.graphics.SweepGradient sweep =
                new android.graphics.SweepGradient(f(p, 0), f(p, 1), colors, stops);
            Matrix start = new Matrix();
            start.setRotate((float) Math.toDegrees(f(p, 2)), f(p, 0), f(p, 1));
            sweep.setLocalMatrix(start);
            return sweep;
          }
        default:
          return null;
      }
    } catch (JSONException e) {
      return null;
    }
  }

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
    JSONObject gradient = p.optJSONObject("shader");
    if (gradient != null) paint.setShader(shaderOf(gradient));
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
      java.lang.ref.WeakReference<Typeface> own =
          p.has("font")
              ? FACES.get(p.optString("font"))
              : p.has("google")
                  ? GOOGLE_FACES.get(
                      googleKey(
                          p.optString("google"), p.optInt("weight", 400), p.optBoolean("italic")))
                  : null;
      Typeface face = own != null ? own.get() : null;
      paint.setTypeface(
          face != null
              ? Typeface.create(face, p.optInt("weight", 400), p.optBoolean("italic"))
              : Typeface.create(family, p.optInt("weight", 400), p.optBoolean("italic")));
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
