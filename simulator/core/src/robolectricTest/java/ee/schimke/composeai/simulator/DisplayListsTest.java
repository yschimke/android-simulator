package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import android.app.Activity;
import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.graphics.drawable.GradientDrawable;
import android.view.Display;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.util.Base64;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.Robolectric;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * {@link DisplayLists}: a view tree recorded as a display list and drawn again from it is the view
 * tree drawn directly, and what the format cannot describe crosses as pixels.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class DisplayListsTest {

  private static final int WIDTH = 360;
  private static final int HEIGHT = 520;

  @Test
  public void letterSpacedTextInTheSystemFaceCarriesItsAdvances() throws Exception {
    Paint paint = new Paint();
    paint.setTextSize(20);
    paint.setLetterSpacing(0.1f);
    JSONObject system = spacedText(paint);
    float[] widths = new float[3];
    paint.getTextWidths("Abc", widths);
    JSONArray advances = system.getJSONArray("advances");
    assertEquals(3, advances.length());
    assertEquals(widths[1], (float) advances.getDouble(1), 0.01f);

    // Bold serif is the system serif face at 700, so named and spaced as that face.
    paint.setTypeface(Typeface.create(Typeface.SERIF, 700, false));
    JSONObject serif = spacedText(paint);
    assertEquals("serif", serif.getString("family"));
    assertTrue(serif.has("advances"));
  }

  @Test
  public void anAppsOwnFaceIsTextInItsFontSentOnce() throws Exception {
    Typeface own = Typeface.create("cursive", Typeface.NORMAL);
    org.junit.Assume.assumeTrue(
        "no face other than the system ones here", DisplayLists.systemFamily(own) == null);
    DisplayLists.Images images = new DisplayLists.Images();
    DisplayListCanvas recorder = new DisplayListCanvas(200, 50, images);
    Paint paint = new Paint();
    paint.setTextSize(20);
    recorder.drawText("Plain", 10, 30, paint);
    paint.setTypeface(own);
    paint.setUnderlineText(true);
    recorder.drawText("Own", 10, 30, paint);
    recorder.drawText("Own again", 10, 30, paint);
    JSONArray ops = recorder.ops();
    assertFalse(ops.getJSONArray(ops.length() - 3).getJSONObject(4).has("font"));
    JSONObject own1 = ops.getJSONArray(ops.length() - 2).getJSONObject(4);
    JSONObject own2 = ops.getJSONArray(ops.length() - 1).getJSONObject(4);
    assertEquals("text", ops.getJSONArray(ops.length() - 2).getString(0));
    assertTrue(own1.getBoolean("underline"));
    String digest = own1.getString("font");
    assertEquals(digest, own2.getString("font"));
    // The file goes with the frame once: the next frame of the stream names it alone.
    JSONObject fonts = images.drainFonts();
    assertEquals(1, fonts.length());
    assertTrue(Base64.getDecoder().decode(fonts.getString(digest)).length > 1000);
    recorder.drawText("Own", 10, 30, paint);
    assertEquals(0, images.drainFonts().length());
    assertEquals("sans-serif", DisplayLists.systemFamily(Typeface.DEFAULT));
    assertEquals("monospace", DisplayLists.systemFamily(Typeface.MONOSPACE));
  }

  @Test
  public void aGoogleFontFromTheHostsCacheIsNamedNotSent() throws Exception {
    Typeface own = Typeface.create("cursive", Typeface.NORMAL);
    org.junit.Assume.assumeTrue(
        "no face other than the system ones here", DisplayLists.systemFamily(own) == null);
    DisplayLists.FontFile file = DisplayLists.fontFile(own);
    org.junit.Assume.assumeTrue("no font bytes here", file != null);
    // The host's cache holds the file Play services' provider hands the app as Lato.
    java.io.File cache = java.nio.file.Files.createTempDirectory("fonts").toFile();
    java.io.File play = new java.io.File(cache, "play/lato-700.ttf");
    play.getParentFile().mkdirs();
    java.nio.file.Files.write(play.toPath(), file.bytes);
    String was = System.getProperty(GoogleFontsCache.PROPERTY);
    System.setProperty(GoogleFontsCache.PROPERTY, cache.getPath());
    try {
      java.io.File handed = GoogleFontsCache.play("Lato", 700, false, 0);
      assertEquals(play, handed);
      Typeface lato = Typeface.createFromFile(handed);
      DisplayLists.Images images = new DisplayLists.Images();
      DisplayListCanvas recorder = new DisplayListCanvas(200, 50, images);
      Paint paint = new Paint();
      paint.setTextSize(20);
      paint.setTypeface(lato);
      recorder.drawText("Lato", 10, 30, paint);
      JSONArray ops = recorder.ops();
      JSONObject p = ops.getJSONArray(ops.length() - 1).getJSONObject(4);
      assertEquals("text", ops.getJSONArray(ops.length() - 1).getString(0));
      assertEquals("Lato", p.getString("google"));
      assertFalse(p.has("font"));
      // Named, so the frame carries no file.
      assertEquals(0, images.drainFonts().length());
    } finally {
      GoogleFontsCache.forgetHanded();
      if (was == null) System.clearProperty(GoogleFontsCache.PROPERTY);
      else System.setProperty(GoogleFontsCache.PROPERTY, was);
    }
  }

  @Test
  public void anIconFontsPrivateUseGlyphIsRecordedAsPixels() throws Exception {
    DisplayListCanvas recorder = new DisplayListCanvas(100, 50, new DisplayLists.Images());
    Paint paint = new Paint();
    paint.setTextSize(20);
    recorder.drawText("Done", 10, 30, paint);
    // U+F012C, a vector-icons check mark: no system face has it.
    recorder.drawText(new String(Character.toChars(0xF012C)), 10, 30, paint);
    JSONArray ops = recorder.ops();
    assertEquals("text", ops.getJSONArray(ops.length() - 2).getString(0));
    assertEquals("raster", ops.getJSONArray(ops.length() - 1).getString(0));
    assertTrue(DisplayListCanvas.privateUse("\uE5CA"));
    assertFalse(DisplayListCanvas.privateUse("Café ✓"));
  }

  private static JSONObject spacedText(Paint paint) throws Exception {
    DisplayListCanvas recorder = new DisplayListCanvas(100, 50, new DisplayLists.Images());
    recorder.drawText("Abc", 10, 30, paint);
    JSONArray ops = recorder.ops();
    JSONArray text = ops.getJSONArray(ops.length() - 1);
    assertEquals("text", text.getString(0));
    return text.getJSONObject(4);
  }

  @Test
  public void aReplayedFrameIsTheViewDrawnDirectly() throws Exception {
    View root = tree(RuntimeEnvironment.getApplication());

    Bitmap direct = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    root.draw(new Canvas(direct));

    // Through JSON text, as a frontend receives it.
    JSONObject frame = new JSONObject(DisplayLists.record(root).toString());
    Bitmap replayed = Bitmap.createBitmap(WIDTH, HEIGHT, Bitmap.Config.ARGB_8888);
    DisplayLists.replay(frame, new Canvas(replayed), new HashMap<>());

    int differing = differing(direct, replayed);
    assertTrue(
        differing + " of " + WIDTH * HEIGHT + " pixels differ", differing < WIDTH * HEIGHT / 200);
  }

  @Test
  public void shapesTextImagesAndAGradientAreOperations() throws Exception {
    JSONObject frame = DisplayLists.record(tree(RuntimeEnvironment.getApplication()));
    Set<String> names = names(frame.getJSONArray("ops"));
    for (String name :
        new String[] {"matrix", "rect", "rrect", "oval", "arc", "line", "path", "text", "image"}) {
      assertTrue(name + " in " + names, names.contains(name));
    }
    assertTrue("text as text: " + frame.getJSONArray("ops"), hasText(frame, "Display lists"));
    // The gradient background is a paint's shader, drawn by the frontend: no pixels but the image.
    assertEquals(0, frame.getInt("rasters"));
    assertEquals(1, frame.getJSONObject("images").length());
    assertTrue(frame.getJSONArray("ops").toString(), frame.getJSONArray("ops").toString().contains("\"shader\""));
  }

  @Test
  public void aCircleIsSvgPathDataWithItsConicsAsCubics() throws Exception {
    Path circle = new Path();
    circle.addCircle(50, 50, 40, Path.Direction.CW);
    JSONObject path = DisplayLists.path(circle);
    String d = path.getString("d");
    assertTrue(d, d.startsWith("M90 50C"));
    assertTrue(d, d.endsWith("Z"));
    assertEquals("winding", path.getString("fill"));

    Bitmap direct = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    new Canvas(direct).drawPath(circle, paint);
    Bitmap back = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    new Canvas(back).drawPath(DisplayLists.pathOf(path), paint);
    // A cubic is not the conic it stands for: their edges' anti-aliasing differs a little.
    assertTrue(differing(direct, back) < 80);
  }

  @Test
  public void aLineDrawnWithAFillPaintKeepsItsStroke() throws Exception {
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setColor(0xff1565c0);
    paint.setStrokeWidth(8);
    paint.setStrokeCap(Paint.Cap.ROUND);
    DisplayListCanvas canvas = new DisplayListCanvas(100, 100, new DisplayLists.Images());
    canvas.drawLine(10, 10, 90, 90, paint);
    JSONObject recorded = canvas.ops().getJSONArray(canvas.ops().length() - 1).getJSONObject(5);
    assertEquals("stroke", recorded.getString("s"));
    assertEquals(8, recorded.getInt("w"));
    assertEquals("round", recorded.getString("cap"));
  }

  @Test
  public void aBitmapIsScaledByItsDensityAgainstTheCanvas() throws Exception {
    DisplayListCanvas canvas = new DisplayListCanvas(200, 200, new DisplayLists.Images());
    canvas.setDensity(320);
    Bitmap bitmap = checkerboard();
    bitmap.setDensity(160);
    canvas.drawBitmap(bitmap, 10, 20, null);
    JSONArray dst = canvas.ops().getJSONArray(canvas.ops().length() - 1).getJSONArray(3);
    assertEquals(10, dst.getInt(0));
    assertEquals(20, dst.getInt(1));
    assertEquals(10 + 32, dst.getInt(2));
    assertEquals(20 + 32, dst.getInt(3));
  }

  @Test
  public void aBitmapDrawnWithAMatrixIsNotScaledByDensity() throws Exception {
    DisplayListCanvas canvas = new DisplayListCanvas(200, 200, new DisplayLists.Images());
    canvas.setDensity(320);
    Bitmap bitmap = checkerboard();
    bitmap.setDensity(160);
    canvas.drawBitmap(bitmap, new android.graphics.Matrix(), null);
    JSONArray ops = canvas.ops();
    JSONArray dst = null;
    for (int i = 0; i < ops.length(); i++) {
      if (ops.getJSONArray(i).getString(0).equals("image")) dst = ops.getJSONArray(i).getJSONArray(3);
    }
    assertEquals(16, dst.getInt(2));
    assertEquals(16, dst.getInt(3));
  }

  /** Before API 34 a path can't be walked: draws under a path clip are pixels, clipped by it. */
  @Test
  @Config(sdk = 33)
  public void aPathClipThePlatformCannotWalkStillClips() throws Exception {
    for (boolean out : new boolean[] {false, true}) {
      Paint paint = new Paint();
      paint.setColor(0xffc62828);
      Path circle = new Path();
      circle.addCircle(50, 50, 30, Path.Direction.CW);
      java.util.function.Consumer<Canvas> scene =
          canvas -> {
            canvas.drawColor(Color.WHITE);
            canvas.save();
            canvas.translate(5, 5);
            if (out) {
              canvas.clipOutPath(circle);
            } else {
              canvas.clipPath(circle);
            }
            canvas.drawRect(0, 0, 100, 100, paint);
            canvas.restore();
            canvas.drawRect(0, 90, 20, 100, paint);
          };

      Bitmap direct = Bitmap.createBitmap(110, 110, Bitmap.Config.ARGB_8888);
      scene.accept(new Canvas(direct));
      DisplayLists.Images images = new DisplayLists.Images();
      DisplayListCanvas recorder = new DisplayListCanvas(110, 110, images);
      scene.accept(recorder);
      JSONObject frame =
          new JSONObject()
              .put("format", DisplayLists.FORMAT)
              .put("width", 110)
              .put("height", 110)
              .put("images", images.drain())
              .put("ops", recorder.ops());
      Bitmap replayed = Bitmap.createBitmap(110, 110, Bitmap.Config.ARGB_8888);
      DisplayLists.replay(new JSONObject(frame.toString()), new Canvas(replayed), new HashMap<>());

      assertTrue(out + ": " + differing(direct, replayed), differing(direct, replayed) < 40);
      // The rect after the restore is an op again.
      JSONArray ops = recorder.ops();
      assertEquals("rect", ops.getJSONArray(ops.length() - 1).getString(0));
    }
  }

  /**
   * A frontend subtracts a clip path even-odd: a difference clip's path is recorded simplified, so
   * even-odd covers what its winding fill does, overlapping contours included.
   */
  @Test
  public void aDifferenceClipsPathMeansTheSameEvenOdd() throws Exception {
    Path circles = new Path();
    circles.addCircle(40, 50, 30, Path.Direction.CW);
    circles.addCircle(60, 50, 30, Path.Direction.CW);
    DisplayListCanvas canvas = new DisplayListCanvas(100, 100, new DisplayLists.Images());
    canvas.clipOutPath(circles);
    JSONObject recorded = null;
    JSONArray ops = canvas.ops();
    for (int i = 0; i < ops.length(); i++) {
      if (ops.getJSONArray(i).getString(0).equals("clipPath")) {
        recorded = ops.getJSONArray(i).getJSONObject(1);
      }
    }
    Path evenOdd = DisplayLists.pathOf(recorded);
    evenOdd.setFillType(Path.FillType.EVEN_ODD);

    Paint paint = new Paint();
    Bitmap winding = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    new Canvas(winding).drawPath(circles, paint);
    Bitmap asRecorded = Bitmap.createBitmap(100, 100, Bitmap.Config.ARGB_8888);
    new Canvas(asRecorded).drawPath(evenOdd, paint);
    assertTrue(recorded + " " + differing(winding, asRecorded), differing(winding, asRecorded) < 80);
  }

  /**
   * An even-odd path's crossing contours are recorded simplified as well, as contours that do not
   * cross, for a player that winds a difference clip's contours by their nesting.
   */
  @Test
  public void aDifferenceClipsEvenOddPathIsSimplified() throws Exception {
    Path squares = new Path();
    squares.setFillType(Path.FillType.EVEN_ODD);
    squares.addRect(0, 0, 20, 20, Path.Direction.CW);
    squares.addRect(10, 10, 30, 30, Path.Direction.CW);
    DisplayListCanvas canvas = new DisplayListCanvas(100, 100, new DisplayLists.Images());
    canvas.clipOutPath(squares);
    JSONObject recorded = null;
    JSONArray ops = canvas.ops();
    for (int i = 0; i < ops.length(); i++) {
      if (ops.getJSONArray(i).getString(0).equals("clipPath")) {
        recorded = ops.getJSONArray(i).getJSONObject(1);
      }
    }
    // Two contours, a ring and its hole, where there were two crossing squares.
    String d = recorded.getString("d");
    assertEquals(d, 2, d.split("M").length - 1);
    assertTrue(d, !d.startsWith("M0 0L20 0"));

    Paint paint = new Paint();
    Bitmap evenOdd = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888);
    new Canvas(evenOdd).drawPath(squares, paint);
    Bitmap asRecorded = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888);
    new Canvas(asRecorded).drawPath(DisplayLists.pathOf(recorded), paint);
    assertEquals(d, 0, differing(evenOdd, asRecorded));
  }

  /** A clip made under perspective clips the draws under it, which are pixels, where it is. */
  @Test
  public void aClipUnderPerspectiveClipsWhereItIs() throws Exception {
    Paint paint = new Paint();
    paint.setColor(0xffc62828);
    android.graphics.Matrix perspective = new android.graphics.Matrix();
    perspective.setPolyToPoly(
        new float[] {0, 0, 50, 0, 50, 50, 0, 50}, 0,
        new float[] {10, 10, 100, 0, 100, 100, 10, 60}, 0,
        4);
    int differing =
        roundTrip(
            110,
            110,
            canvas -> {
              canvas.drawColor(Color.WHITE);
              canvas.save();
              canvas.concat(perspective);
              canvas.clipRect(0, 0, 50, 50);
              canvas.drawRect(-20, -20, 80, 80, paint);
              canvas.restore();
            });
    // Android clips a rect without anti-aliasing and a path with it: the slanted edges differ.
    assertTrue("" + differing, differing < 200);
  }

  /** Clearing under a path clip the platform cannot walk clears only what the path lets through. */
  @Test
  @Config(sdk = 33)
  public void aClearUnderAPathClipClearsOnlyThere() throws Exception {
    Path circle = new Path();
    circle.addCircle(50, 50, 30, Path.Direction.CW);
    for (android.graphics.PorterDuff.Mode mode :
        new android.graphics.PorterDuff.Mode[] {
          android.graphics.PorterDuff.Mode.CLEAR, android.graphics.PorterDuff.Mode.SRC
        }) {
      int differing =
          roundTrip(
              100,
              100,
              canvas -> {
                canvas.drawColor(0xffc62828);
                canvas.save();
                canvas.clipOutPath(circle);
                canvas.drawColor(0x802e7d32, mode);
                canvas.restore();
              });
      assertTrue(mode + ": " + differing, differing < 40);
    }
  }

  /** Plain text is laid out bidirectionally, as {@code drawText} does; a run keeps its order. */
  @Test
  public void plainTextKeepsItsBidiLayout() throws Exception {
    Paint paint = new Paint();
    paint.setTextSize(30);
    String mixed = "abc \u05d0\u05d1\u05d2 12!";
    int plain = roundTrip(300, 50, canvas -> canvas.drawText(mixed, 10, 40, paint));
    assertTrue("plain " + plain, plain < 20);
    int run =
        roundTrip(
            300,
            50,
            canvas ->
                canvas.drawTextRun(mixed, 0, mixed.length(), 0, mixed.length(), 10, 40, false, paint));
    assertTrue("run " + run, run < 20);
  }

  /** An alpha-only bitmap is a mask of its paint's color. */
  @Test
  public void anAlphaMaskIsDrawnInItsPaintsColor() throws Exception {
    Bitmap mask = Bitmap.createBitmap(40, 40, Bitmap.Config.ALPHA_8);
    new Canvas(mask).drawCircle(20, 20, 15, new Paint());
    Paint paint = new Paint();
    paint.setColor(0xffc62828);
    int differing =
        roundTrip(
            60,
            60,
            canvas -> {
              canvas.drawColor(Color.WHITE);
              canvas.drawBitmap(mask, 10, 10, paint);
            });
    assertTrue("" + differing, differing < 20);
  }

  /**
   * Inverted bounds are drawn sorted, as Android draws them, and a negative radius draws nothing:
   * a frontend is not sent geometry it cannot build.
   */
  @Test
  public void invertedBoundsAreSortedAndANegativeCircleIsNothing() throws Exception {
    Paint paint = new Paint();
    DisplayListCanvas canvas = new DisplayListCanvas(100, 100, new DisplayLists.Images());
    canvas.drawOval(90, 80, 10, 20, paint);
    canvas.drawArc(90, 80, 10, 20, 0, 90, true, paint);
    canvas.drawRoundRect(90, 80, 10, 20, 5, 5, paint);
    canvas.drawCircle(50, 50, -40, paint);
    JSONArray ops = canvas.ops();
    assertEquals(ops.toString(), 3, ops.length());
    for (int i = 0; i < ops.length(); i++) {
      JSONArray op = ops.getJSONArray(i);
      float[] bounds = {
        (float) op.getDouble(1), (float) op.getDouble(2), (float) op.getDouble(3), (float) op.getDouble(4)
      };
      assertTrue(op.toString(), java.util.Arrays.equals(new float[] {10, 20, 90, 80}, bounds));
    }
  }

  /**
   * A layer whose paint has a color filter is drawn as pixels, the whole layer through its paint,
   * with what is drawn before and after it still ops.
   */
  @Test
  public void aFilteredLayerIsItsContentThroughItsPaint() throws Exception {
    android.graphics.ColorMatrix gray = new android.graphics.ColorMatrix();
    gray.setSaturation(0);
    Paint layer = new Paint();
    layer.setColorFilter(new android.graphics.ColorMatrixColorFilter(gray));
    Paint red = new Paint();
    red.setColor(0xffc62828);
    Paint blue = new Paint();
    blue.setColor(0xff1565c0);
    Bitmap board = checkerboard();
    DisplayListCanvas[] recorded = new DisplayListCanvas[1];
    int differing =
        roundTrip(
            120,
            120,
            canvas -> {
              if (canvas instanceof DisplayListCanvas) recorded[0] = (DisplayListCanvas) canvas;
              canvas.drawColor(Color.WHITE);
              canvas.save();
              canvas.translate(10, 10);
              canvas.saveLayer(0, 0, 80, 80, layer);
              canvas.drawRect(0, 0, 60, 60, red);
              canvas.save();
              canvas.translate(20, 20);
              canvas.drawBitmap(board, 0, 0, null);
              canvas.restore();
              canvas.restore();
              canvas.drawRect(70, 70, 100, 100, blue);
              canvas.restore();
            });
    assertTrue("" + differing, differing < 20);
    Set<String> names = names(recorded[0].ops());
    assertTrue(names.toString(), names.contains("raster") && !names.contains("saveLayer"));
    JSONArray ops = recorded[0].ops();
    assertEquals("restore", ops.getJSONArray(ops.length() - 1).getString(0));
    assertEquals("rect", ops.getJSONArray(ops.length() - 2).getString(0));
  }

  /** A bitmap changed after it was drawn in a filtered layer leaves the layer as it was drawn. */
  @Test
  public void aFilteredLayerKeepsABitmapAsItWasDrawn() throws Exception {
    Paint layer = new Paint();
    layer.setColorFilter(
        new android.graphics.ColorMatrixColorFilter(new android.graphics.ColorMatrix()));
    int differing =
        roundTrip(
            100,
            100,
            canvas -> {
              // Each canvas its own bitmap: the scene changes it.
              Bitmap swatch = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888);
              swatch.eraseColor(Color.RED);
              canvas.drawColor(Color.WHITE);
              canvas.saveLayer(0, 0, 100, 100, layer);
              canvas.drawBitmap(swatch, 30, 30, null);
              swatch.eraseColor(Color.BLUE);
              canvas.restore();
            });
    assertTrue("" + differing, differing < 20);
  }

  /** A draw that is pixels is drawn at the canvas's density, as it is drawn directly. */
  @Test
  public void aRasterIsDrawnAtTheCanvasesDensity() throws Exception {
    Bitmap mask = Bitmap.createBitmap(20, 20, Bitmap.Config.ALPHA_8);
    mask.setDensity(160);
    mask.eraseColor(Color.BLACK);
    Paint paint = new Paint();
    paint.setColor(0xffc62828);
    int differing =
        roundTrip(
            60,
            60,
            canvas -> {
              canvas.setDensity(320);
              canvas.drawColor(Color.WHITE);
              canvas.drawBitmap(mask, 5, 5, paint);
            });
    assertTrue("" + differing, differing < 10);
  }

  /**
   * A raster is device pixels: replayed onto a canvas of another density, it is not scaled, so it
   * stays where the ops beside it are.
   */
  @Test
  public void aRasterIsReplayedWithoutDensityScaling() throws Exception {
    Paint red = new Paint();
    red.setColor(0xffc62828);
    Path wedge = new Path();
    wedge.moveTo(0, 0);
    wedge.lineTo(20, 0);
    wedge.lineTo(0, 20);
    wedge.close();
    DisplayLists.Images images = new DisplayLists.Images();
    DisplayListCanvas recorder = new DisplayListCanvas(60, 60, images);
    // A repeating gradient is a raster.
    Paint gradient = new Paint();
    gradient.setShader(
        new android.graphics.LinearGradient(0, 0, 20, 0, Color.RED, Color.RED, android.graphics.Shader.TileMode.REPEAT));
    recorder.drawRect(0, 0, 20, 20, gradient);
    assertTrue(names(recorder.ops()).contains("raster"));
    JSONObject frame = new JSONObject().put("images", images.drain()).put("ops", recorder.ops());

    Bitmap replayed = Bitmap.createBitmap(60, 60, Bitmap.Config.ARGB_8888);
    Canvas canvas = new Canvas(replayed);
    canvas.setDensity(320);
    DisplayLists.replay(frame, canvas, new HashMap<>());
    assertEquals(Color.RED, replayed.getPixel(10, 10));
    assertEquals(0, replayed.getPixel(30, 30));
  }

  /**
   * A vector drawable draws itself natively, past the canvas's Java draw methods: recorded, it is
   * the drawable's pixels, tinted as a notification's icons are.
   */
  @Test
  @Config(shadows = ee.schimke.composeai.simulator.shadows.SimulatorShadowVectorDrawable.class)
  public void aVectorDrawableIsItsPixels() throws Exception {
    android.content.res.Resources res = RuntimeEnvironment.getApplication().getResources();
    int id = res.getIdentifier("ic_expand_notification", "drawable", "android");
    for (boolean tinted : new boolean[] {false, true}) {
      android.graphics.drawable.Drawable icon = res.getDrawable(id, null).mutate();
      assertTrue(icon.getClass().getName(), icon instanceof android.graphics.drawable.VectorDrawable);
      if (tinted) icon.setTint(0xff1565c0);
      icon.setBounds(6, 6, 42, 42);
      Bitmap direct = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888);
      icon.draw(new Canvas(direct));
      assertTrue("the icon draws", opaque(direct) > 20);
      int differing =
          roundTrip(
              48,
              48,
              canvas -> {
                canvas.drawColor(Color.WHITE);
                canvas.translate(3, 2);
                icon.draw(canvas);
              });
      assertTrue((tinted ? "tinted: " : "") + differing + " pixels differ", differing < 6);
    }
  }

  private static int opaque(Bitmap bitmap) {
    int count = 0;
    for (int y = 0; y < bitmap.getHeight(); y++) {
      for (int x = 0; x < bitmap.getWidth(); x++) {
        if (Color.alpha(bitmap.getPixel(x, y)) > 128) count++;
      }
    }
    return count;
  }

  /** Before API 29 (no {@code Paint.getBlendMode}), a layer with a plain paint is still a layer. */
  @Test
  @Config(sdk = 28)
  public void aLayerIsRecordedBeforeBlendModes() throws Exception {
    Paint half = new Paint();
    half.setAlpha(128);
    DisplayListCanvas canvas = new DisplayListCanvas(100, 100, new DisplayLists.Images());
    canvas.saveLayer(0, 0, 50, 50, half);
    canvas.restore();
    assertTrue(canvas.ops().toString(), names(canvas.ops()).contains("saveLayer"));
  }

  /** Before API 34, intersecting an inverse path keeps its outside: no bounds are recorded. */
  @Test
  @Config(sdk = 33)
  public void anInversePathClipRecordsNoBounds() throws Exception {
    Path circle = new Path();
    circle.addCircle(50, 50, 30, Path.Direction.CW);
    circle.setFillType(Path.FillType.INVERSE_WINDING);
    DisplayListCanvas canvas = new DisplayListCanvas(100, 100, new DisplayLists.Images());
    canvas.clipPath(circle);
    assertTrue(canvas.ops().toString(), !names(canvas.ops()).contains("clipRect"));
  }

  @Test
  public void aTextRunShapedWithItsNeighborsIsPixels() throws Exception {
    DisplayListCanvas canvas = new DisplayListCanvas(200, 50, new DisplayLists.Images());
    Paint paint = new Paint();
    paint.setTextSize(20);
    String word = "\u0645\u0631\u062d\u0628\u0627";
    canvas.drawTextRun(word, 0, word.length(), 0, word.length(), 10, 30, true, paint);
    canvas.drawTextRun(word, 1, 3, 0, word.length(), 10, 30, true, paint);
    assertEquals(1, canvas.rasters());
    assertTrue(hasText(new JSONObject().put("ops", canvas.ops()), word));
  }

  @Test
  public void aWindowClearingItselfLeavesTheWindowBeneath() throws Exception {
    Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
    View red = new View(activity);
    red.setBackgroundColor(Color.RED);
    activity.setContentView(red);
    android.app.Dialog dialog = new android.app.Dialog(activity);
    dialog.getWindow().clearFlags(android.view.WindowManager.LayoutParams.FLAG_DIM_BEHIND);
    dialog.getWindow().setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(0));
    dialog.setContentView(
        new View(activity) {
          @Override
          protected void onDraw(Canvas canvas) {
            canvas.drawColor(Color.BLUE);
            canvas.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
          }
        },
        new ViewGroup.LayoutParams(100, 100));
    dialog.show();
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();

    JSONObject frame = DisplayLists.recordDisplay(Display.DEFAULT_DISPLAY, true);
    int width = frame.getInt("width");
    int height = frame.getInt("height");
    Bitmap replayed = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    DisplayLists.replay(new JSONObject(frame.toString()), new Canvas(replayed), new HashMap<>());
    // Robolectric puts the dialog at the top left, its content below its title (0..100, 46..146):
    // its cleared pixels show the activity's red beneath.
    assertEquals(Color.RED, replayed.getPixel(50, 96));
  }

  @Test
  public void whereAWindowClearsItselfWhatIsBeneathItIsDrawnAgain() throws Exception {
    // A frame converted to Remote Compose has no window layers, so a window's clear would erase
    // the surface beneath it (Flutter's) too: what is beneath is drawn again where it clears.
    DisplayListCanvas recorder = new DisplayListCanvas(100, 100, new DisplayLists.Images());
    recorder.beneath(c -> c.drawColor(Color.GREEN));
    recorder.translate(10, 10);
    recorder.drawColor(Color.BLUE);
    recorder.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);
    recorder.beneath(null);
    recorder.drawColor(Color.TRANSPARENT, android.graphics.PorterDuff.Mode.CLEAR);

    String ops = recorder.ops().toString();
    int clear = ops.indexOf("\"clear\"");
    int green = ops.indexOf(String.valueOf(Color.GREEN));
    assertTrue(ops, clear >= 0 && green > clear);
    // Once the window is drawn, a clear is only a clear.
    assertEquals(ops, green, ops.lastIndexOf(String.valueOf(Color.GREEN)));
  }

  @Test
  public void aDisplaysCutoutIsDrawnOverItsWindows() throws Exception {
    Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
    View white = new View(activity);
    white.setBackgroundColor(Color.WHITE);
    activity.setContentView(white);
    DisplayCutouts.set(DisplayCutouts.Shape.TALL);
    try {
      org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();
      JSONObject frame = DisplayLists.recordDisplay(Display.DEFAULT_DISPLAY, true);
      int width = frame.getInt("width");
      Bitmap replayed = Bitmap.createBitmap(width, frame.getInt("height"), Bitmap.Config.ARGB_8888);
      DisplayLists.replay(new JSONObject(frame.toString()), new Canvas(replayed), new HashMap<>());
      // The tall notch, top centre, black as a screenshot draws it.
      assertEquals(Color.BLACK, replayed.getPixel(width / 2, 2));
    } finally {
      DisplayCutouts.set(DisplayCutouts.Shape.NONE);
    }
  }

  @Test
  public void aDisplaysImagesAreSentOnce() throws Exception {
    Activity activity = Robolectric.buildActivity(Activity.class).setup().get();
    ImageView image = new ImageView(activity);
    image.setImageBitmap(checkerboard());
    activity.setContentView(image);
    org.robolectric.Shadows.shadowOf(android.os.Looper.getMainLooper()).idle();

    JSONObject first = DisplayLists.recordDisplay(Display.DEFAULT_DISPLAY, true);
    assertEquals(DisplayLists.FORMAT, first.getString("format"));
    assertTrue(first.getJSONArray("ops").length() > 0);
    assertTrue(first.getJSONObject("images").length() >= 1);

    JSONObject second = DisplayLists.recordDisplay(Display.DEFAULT_DISPLAY, false);
    assertEquals(0, second.getJSONObject("images").length());
    // Numbered, so a reader sees a frame another took: one stream, counting from 1; reset starts anew.
    assertEquals(1, first.getInt("seq"));
    assertEquals(first.getLong("stream"), second.getLong("stream"));
    assertEquals(2, second.getInt("seq"));
    JSONObject again = DisplayLists.recordDisplay(Display.DEFAULT_DISPLAY, true);
    assertTrue(again.getLong("stream") != first.getLong("stream"));
    assertEquals(1, again.getInt("seq"));
    assertEquals(
        imageIds(first.getJSONArray("ops")), imageIds(second.getJSONArray("ops")));
  }

  /**
   * A bitmap whose pixels change keeps its id, and its new pixels replace the old under it: a
   * frontend holds one image per bitmap, not one per change.
   */
  @Test
  public void aChangedBitmapIsSentAgainUnderItsId() throws Exception {
    DisplayLists.Images images = new DisplayLists.Images();
    Bitmap bitmap = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
    int first = images.id(bitmap);
    images.drain();
    bitmap.eraseColor(Color.RED);
    assertEquals(first, images.id(bitmap));
    assertTrue(images.drain().has(String.valueOf(first)));

    Map<String, Bitmap> replayed = new HashMap<>();
    JSONObject frame =
        new JSONObject()
            .put("images", new JSONObject().put("1", new JSONObject().put("png", DisplayLists.png(bitmap))))
            .put("ops", new JSONArray());
    DisplayLists.replay(frame, new Canvas(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)), replayed);
    assertEquals(Color.RED, replayed.get("1").getPixel(0, 0));
  }

  /**
   * A bitmap drawn, changed and drawn again in one frame is two images: each draw shows the pixels
   * it was drawn with, and the earlier image is dropped after the frame.
   */
  @Test
  public void aBitmapChangedWithinAFrameIsTwoImages() throws Exception {
    Bitmap bitmap = Bitmap.createBitmap(20, 20, Bitmap.Config.ARGB_8888);
    int differing =
        roundTrip(
            60,
            30,
            canvas -> {
              bitmap.eraseColor(Color.RED);
              canvas.drawBitmap(bitmap, 0, 0, null);
              bitmap.eraseColor(Color.BLUE);
              canvas.drawBitmap(bitmap, 30, 0, null);
            });
    assertTrue("" + differing, differing < 10);

    DisplayLists.Images images = new DisplayLists.Images();
    bitmap.eraseColor(Color.RED);
    int first = images.id(bitmap);
    bitmap.eraseColor(Color.BLUE);
    int second = images.id(bitmap);
    assertTrue(first != second);
    images.drain();
    assertEquals(new JSONArray().put(first).toString(), images.dropped().toString());
    // Across frames it is replaced under its id again.
    bitmap.eraseColor(Color.GREEN);
    assertEquals(second, images.id(bitmap));
  }

  /** A bitmap the app no longer holds is dropped: a frame names it, and a frontend forgets it. */
  @Test
  public void aCollectedBitmapIsDropped() throws Exception {
    DisplayLists.Images images = new DisplayLists.Images();
    int id = images.id(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888));
    images.drain();
    JSONArray dropped = new JSONArray();
    for (int tries = 0; tries < 50 && dropped.length() == 0; tries++) {
      System.gc();
      Thread.sleep(20);
      dropped = images.dropped();
    }
    assertEquals(new JSONArray().put(id).toString(), dropped.toString());

    Map<String, Bitmap> replayed = new HashMap<>();
    replayed.put(String.valueOf(id), Bitmap.createBitmap(1, 1, Bitmap.Config.ARGB_8888));
    JSONObject frame = new JSONObject().put("dropped", dropped).put("ops", new JSONArray());
    DisplayLists.replay(frame, new Canvas(Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888)), replayed);
    assertTrue(replayed.isEmpty());
  }

  /**
   * A raster is an image: sent with the first frame that draws it, then drawn by its id while its
   * pixels stay the same, so a quiet screen's frames carry no pixels.
   */
  @Test
  public void anUnchangedRasterIsSentOnce() throws Exception {
    DisplayLists.Images images = new DisplayLists.Images();
    JSONObject first = gradientFrame(images, Color.RED);
    JSONObject second = gradientFrame(images, Color.RED);
    int id = rasterId(first);
    assertTrue(first.getJSONObject("images").has(String.valueOf(id)));
    assertEquals(0, second.getJSONObject("images").length());
    assertEquals(id, rasterId(second));
    // Nothing dropped: a frame leaves `dropped` out.
    assertTrue(second.optJSONArray("dropped") == null);

    Map<String, Bitmap> replayed = new HashMap<>();
    for (JSONObject frame : new JSONObject[] {first, second}) {
      Bitmap pixels = Bitmap.createBitmap(40, 40, Bitmap.Config.ARGB_8888);
      DisplayLists.replay(new JSONObject(frame.toString()), new Canvas(pixels), replayed);
      assertEquals(Color.RED, pixels.getPixel(10, 10));
    }
  }

  /** A raster whose pixels change is a new image; the one no frame draws any more is dropped. */
  @Test
  public void aChangedRasterIsANewImageAndTheOldOneIsDropped() throws Exception {
    DisplayLists.Images images = new DisplayLists.Images();
    int red = rasterId(gradientFrame(images, Color.RED));
    JSONObject blue = gradientFrame(images, Color.BLUE);
    int id = rasterId(blue);
    assertTrue(id != red);
    assertTrue(blue.getJSONObject("images").has(String.valueOf(id)));
    assertEquals(new JSONArray().put(red).toString(), blue.getJSONArray("dropped").toString());
  }

  /** A raster no later frame draws is dropped, as a bitmap the app lets go of is. */
  @Test
  public void aRasterNoFrameDrawsIsDropped() throws Exception {
    DisplayLists.Images images = new DisplayLists.Images();
    int id = rasterId(gradientFrame(images, Color.RED));
    JSONObject empty = DisplayLists.frame(new DisplayListCanvas(40, 40, images), 40, 40, images);
    assertEquals(new JSONArray().put(id).toString(), empty.getJSONArray("dropped").toString());
  }

  /** Each gradient Canvas 2D draws is an operation, drawn again as Android draws it. */
  @Test
  public void gradientsAreOperations() throws Exception {
    android.graphics.Shader.TileMode clamp = android.graphics.Shader.TileMode.CLAMP;
    int[] colors = {0xffc62828, 0xff1565c0, 0xff2e7d32};
    float[] stops = {0f, 0.3f, 1f};
    Matrix turned = new Matrix();
    turned.setRotate(30, 60, 60);
    turned.postScale(0.8f, 0.8f, 60, 60);
    android.graphics.Shader[] shaders = {
      new android.graphics.LinearGradient(10, 10, 110, 70, colors, stops, clamp),
      new android.graphics.LinearGradient(0, 0, 0, 120, 0xff6a1b9a, 0xff00838f, clamp),
      new android.graphics.RadialGradient(60, 60, 50, colors, null, clamp),
      new android.graphics.RadialGradient(
          40, 50, 5, 60, 60, 55,
          new long[] {Color.pack(0xffc62828), Color.pack(0xff1565c0)}, null, clamp),
      new android.graphics.SweepGradient(60, 60, colors, null),
      rotated(new android.graphics.SweepGradient(60, 60, colors, stops), turned),
      rotated(new android.graphics.LinearGradient(10, 60, 110, 60, colors, null, clamp), turned),
    };
    for (android.graphics.Shader shader : shaders) {
      Paint paint = new Paint();
      paint.setShader(shader);
      DisplayListCanvas[] recorded = new DisplayListCanvas[1];
      int differing =
          roundTrip(
              120,
              120,
              canvas -> {
                if (canvas instanceof DisplayListCanvas) recorded[0] = (DisplayListCanvas) canvas;
                canvas.drawColor(Color.WHITE);
                canvas.drawRoundRect(5, 5, 115, 115, 12, 12, paint);
              });
      assertEquals(shader.getClass().getSimpleName(), 0, recorded[0].rasters());
      assertTrue(shader.getClass().getSimpleName() + ": " + differing, differing < 40);
    }
  }

  /** A gradient's alpha is its colors' times its paint's, as Android draws it. */
  @Test
  public void aTranslucentGradientKeepsItsPaintsAlpha() throws Exception {
    Paint paint = new Paint();
    paint.setShader(
        new android.graphics.LinearGradient(
            0, 0, 100, 0, 0xffffffff, 0x00000000, android.graphics.Shader.TileMode.CLAMP));
    paint.setAlpha(128);
    int differing =
        roundTrip(
            100,
            40,
            canvas -> {
              canvas.drawColor(0xff1565c0);
              canvas.drawRect(0, 0, 100, 40, paint);
            });
    assertTrue("" + differing, differing < 10);
  }

  /**
   * What Canvas 2D cannot draw as Android does stays pixels: a repeating gradient, one under a
   * skewing local matrix, a bitmap's pixels, and text, which the frontend draws in its own space.
   */
  @Test
  public void otherShadersAndGradientTextArePixels() throws Exception {
    android.graphics.Shader.TileMode clamp = android.graphics.Shader.TileMode.CLAMP;
    Matrix skew = new Matrix();
    skew.setSkew(0.5f, 0);
    Bitmap tile = Bitmap.createBitmap(4, 4, Bitmap.Config.ARGB_8888);
    android.graphics.Shader[] shaders = {
      new android.graphics.LinearGradient(
          0, 0, 10, 0, Color.RED, Color.BLUE, android.graphics.Shader.TileMode.MIRROR),
      rotated(new android.graphics.LinearGradient(0, 0, 10, 0, Color.RED, Color.BLUE, clamp), skew),
      new android.graphics.BitmapShader(tile, clamp, clamp),
    };
    for (android.graphics.Shader shader : shaders) {
      Paint paint = new Paint();
      paint.setShader(shader);
      DisplayListCanvas canvas = new DisplayListCanvas(50, 50, new DisplayLists.Images());
      canvas.drawRect(0, 0, 50, 50, paint);
      assertEquals(shader.toString(), 1, canvas.rasters());
    }
    Paint text = new Paint();
    text.setTextSize(20);
    text.setShader(new android.graphics.LinearGradient(0, 0, 50, 0, Color.RED, Color.BLUE, clamp));
    DisplayListCanvas canvas = new DisplayListCanvas(100, 50, new DisplayLists.Images());
    canvas.drawText("Hi", 10, 30, text);
    assertEquals(1, canvas.rasters());
  }

  private static android.graphics.Shader rotated(android.graphics.Shader shader, Matrix matrix) {
    shader.setLocalMatrix(matrix);
    return shader;
  }

  /** A frame of one repeating gradient (a raster) of [color], recorded against [images]. */
  private static JSONObject gradientFrame(DisplayLists.Images images, int color) {
    DisplayListCanvas canvas = new DisplayListCanvas(40, 40, images);
    Paint gradient = new Paint();
    gradient.setShader(
        new android.graphics.LinearGradient(
            0, 0, 20, 0, color, color, android.graphics.Shader.TileMode.REPEAT));
    canvas.drawRect(0, 0, 20, 20, gradient);
    return DisplayLists.frame(canvas, 40, 40, images);
  }

  /** The image id of [frame]'s one raster. */
  private static int rasterId(JSONObject frame) throws Exception {
    JSONArray ops = frame.getJSONArray("ops");
    for (int i = 0; i < ops.length(); i++) {
      JSONArray op = ops.getJSONArray(i);
      if (op.getString(0).equals("raster")) return op.getInt(5);
    }
    throw new AssertionError("no raster in " + ops);
  }

  // -----------------------------------------------------------------------------------------------

  /** Views of every kind of draw: backgrounds, text, shapes, a path, an image, alpha, rotation. */
  private static View tree(Context context) {
    LinearLayout column = new LinearLayout(context);
    column.setOrientation(LinearLayout.VERTICAL);
    column.setBackgroundColor(Color.WHITE);

    TextView title = new TextView(context);
    title.setText("Display lists");
    title.setTextSize(24);
    title.setTextColor(0xff1a237e);
    column.addView(title, new LinearLayout.LayoutParams(WIDTH, 80));

    column.addView(new Shapes(context), new LinearLayout.LayoutParams(WIDTH, 200));

    FrameLayout row = new FrameLayout(context);
    ImageView image = new ImageView(context);
    image.setImageBitmap(checkerboard());
    row.addView(image, new FrameLayout.LayoutParams(64, 64));
    View faded = new View(context);
    faded.setBackgroundColor(0xff2e7d32);
    faded.setAlpha(0.5f);
    FrameLayout.LayoutParams fadedParams = new FrameLayout.LayoutParams(80, 60);
    fadedParams.leftMargin = 100;
    row.addView(faded, fadedParams);
    View turned = new View(context);
    turned.setBackgroundColor(0xffef6c00);
    turned.setRotation(20f);
    FrameLayout.LayoutParams turnedParams = new FrameLayout.LayoutParams(60, 60);
    turnedParams.leftMargin = 220;
    row.addView(turned, turnedParams);
    column.addView(row, new LinearLayout.LayoutParams(WIDTH, 100));

    View gradient = new View(context);
    gradient.setBackground(
        new GradientDrawable(
            GradientDrawable.Orientation.LEFT_RIGHT, new int[] {0xff6a1b9a, 0xff00838f}));
    column.addView(gradient, new LinearLayout.LayoutParams(WIDTH, 80));

    column.measure(
        View.MeasureSpec.makeMeasureSpec(WIDTH, View.MeasureSpec.EXACTLY),
        View.MeasureSpec.makeMeasureSpec(HEIGHT, View.MeasureSpec.EXACTLY));
    column.layout(0, 0, WIDTH, HEIGHT);
    return column;
  }

  /** A custom view's own drawing: a stroke, rounded rect, oval, arc, line and a clipped path. */
  private static final class Shapes extends View {
    Shapes(Context context) {
      super(context);
      setLayoutParams(new ViewGroup.LayoutParams(WIDTH, 200));
    }

    @Override
    protected void onDraw(Canvas canvas) {
      Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
      fill.setColor(0xffc62828);
      Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
      stroke.setStyle(Paint.Style.STROKE);
      stroke.setStrokeWidth(6);
      stroke.setStrokeCap(Paint.Cap.ROUND);
      stroke.setColor(0xff1565c0);

      canvas.drawRect(10, 10, 90, 70, stroke);
      canvas.drawRoundRect(new RectF(110, 10, 190, 70), 16, 16, fill);
      canvas.drawOval(210, 10, 290, 70, fill);
      canvas.drawArc(new RectF(10, 100, 90, 180), 30, 240, true, fill);
      canvas.drawLine(110, 100, 190, 180, stroke);

      canvas.save();
      Path clip = new Path();
      clip.addCircle(250, 140, 40, Path.Direction.CW);
      canvas.clipPath(clip);
      Path triangle = new Path();
      triangle.moveTo(200, 100);
      triangle.lineTo(300, 100);
      triangle.quadTo(320, 150, 250, 190);
      triangle.cubicTo(230, 170, 210, 150, 200, 100);
      triangle.close();
      canvas.drawPath(triangle, fill);
      canvas.restore();
    }
  }

  private static Bitmap checkerboard() {
    Bitmap bitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888);
    for (int y = 0; y < 16; y++) {
      for (int x = 0; x < 16; x++) {
        bitmap.setPixel(x, y, ((x / 4 + y / 4) % 2 == 0) ? Color.BLACK : Color.YELLOW);
      }
    }
    return bitmap;
  }

  /** Pixels differing between [scene] drawn directly and drawn from its display list. */
  private static int roundTrip(int width, int height, java.util.function.Consumer<Canvas> scene)
      throws Exception {
    Bitmap direct = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    scene.accept(new Canvas(direct));
    DisplayLists.Images images = new DisplayLists.Images();
    DisplayListCanvas recorder = new DisplayListCanvas(width, height, images);
    scene.accept(recorder);
    JSONObject frame =
        new JSONObject()
            .put("format", DisplayLists.FORMAT)
            .put("width", width)
            .put("height", height)
            .put("images", images.drain())
            .put("ops", recorder.ops());
    Bitmap replayed = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888);
    DisplayLists.replay(new JSONObject(frame.toString()), new Canvas(replayed), new HashMap<>());
    return differing(direct, replayed);
  }

  /** Pixels whose channels differ by more than a little anti-aliasing would. */
  private static int differing(Bitmap a, Bitmap b) {
    int count = 0;
    for (int y = 0; y < a.getHeight(); y++) {
      for (int x = 0; x < a.getWidth(); x++) {
        int p = a.getPixel(x, y);
        int q = b.getPixel(x, y);
        int delta =
            Math.max(
                Math.max(
                    Math.abs(Color.alpha(p) - Color.alpha(q)), Math.abs(Color.red(p) - Color.red(q))),
                Math.max(
                    Math.abs(Color.green(p) - Color.green(q)),
                    Math.abs(Color.blue(p) - Color.blue(q))));
        if (delta > 48) count++;
      }
    }
    return count;
  }

  @Test
  public void aNotificationTemplatesSavesAndRestoresBalance() throws Exception {
    // A template's views save through Canvas methods the recorder does not override; each such
    // save's restore used to be recorded without its save, so the frame popped its host's state.
    android.app.Application app = RuntimeEnvironment.getApplication();
    android.app.Notification n =
        new android.app.Notification.Builder(app, "c")
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("Ada")
            .setContentText("Lunch?")
            .addAction(new android.app.Notification.Action.Builder(null, "Reply", null).build())
            .build();
    android.app.Notification.Builder builder =
        android.app.Notification.Builder.recoverBuilder(app, n);
    for (android.widget.RemoteViews views :
        new android.widget.RemoteViews[] {
          builder.createContentView(), builder.createBigContentView()
        }) {
      FrameLayout card = new FrameLayout(app);
      card.setBackground(new android.graphics.drawable.GradientDrawable());
      card.setClipToOutline(true);
      card.addView(views.apply(app, card));
      card.measure(
          View.MeasureSpec.makeMeasureSpec(1000, View.MeasureSpec.EXACTLY),
          View.MeasureSpec.makeMeasureSpec(0, View.MeasureSpec.UNSPECIFIED));
      card.layout(0, 0, card.getMeasuredWidth(), card.getMeasuredHeight());
      JSONObject frame = DisplayLists.record(card);
      JSONArray ops = frame.getJSONArray("ops");
      int depth = 0;
      for (int i = 0; i < ops.length(); i++) {
        String op = ops.getJSONArray(i).getString(0);
        if (op.equals("save") || op.equals("saveLayer")) depth++;
        if (op.equals("restore")) depth--;
        assertTrue("a restore with no save at op " + i, depth >= 0);
      }
      assertEquals(0, depth);
      Canvas canvas = new Canvas(Bitmap.createBitmap(1000, 400, Bitmap.Config.ARGB_8888));
      DisplayLists.replay(frame, canvas, new HashMap<>());
      assertEquals(1, canvas.getSaveCount());
    }
  }

  private static Set<String> names(JSONArray ops) throws Exception {
    Set<String> names = new HashSet<>();
    for (int i = 0; i < ops.length(); i++) names.add(ops.getJSONArray(i).getString(0));
    return names;
  }

  private static boolean hasText(JSONObject frame, String text) throws Exception {
    JSONArray ops = frame.getJSONArray("ops");
    StringBuilder all = new StringBuilder();
    for (int i = 0; i < ops.length(); i++) {
      JSONArray op = ops.getJSONArray(i);
      if (op.getString(0).equals("text")) all.append(op.getString(1));
    }
    return all.toString().contains(text);
  }

  private static Map<Integer, Integer> imageIds(JSONArray ops) throws Exception {
    Map<Integer, Integer> ids = new HashMap<>();
    for (int i = 0; i < ops.length(); i++) {
      JSONArray op = ops.getJSONArray(i);
      if (op.getString(0).equals("image")) ids.merge(op.getInt(1), 1, Integer::sum);
    }
    return ids;
  }

  @Test
  public void aScrollBarIsRecorded() throws Exception {
    // A list's scroll bar replays where the list draws it.
    android.content.Context context = org.robolectric.RuntimeEnvironment.getApplication();
    android.widget.ScrollView scroll = new android.widget.ScrollView(context);
    scroll.setVerticalScrollBarEnabled(true);
    scroll.setScrollbarFadingEnabled(false);
    android.widget.LinearLayout column = new android.widget.LinearLayout(context);
    column.setOrientation(android.widget.LinearLayout.VERTICAL);
    for (int i = 0; i < 40; i++) {
      android.widget.TextView row = new android.widget.TextView(context);
      row.setText("row " + i);
      row.setHeight(60);
      column.addView(row);
    }
    scroll.addView(column);
    scroll.measure(
        android.view.View.MeasureSpec.makeMeasureSpec(400, android.view.View.MeasureSpec.EXACTLY),
        android.view.View.MeasureSpec.makeMeasureSpec(600, android.view.View.MeasureSpec.EXACTLY));
    scroll.layout(0, 0, 400, 600);
    scroll.scrollTo(0, 300);
    Bitmap direct = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888);
    scroll.draw(new Canvas(direct));
    JSONObject frame = DisplayLists.record(scroll);
    Bitmap replayed = Bitmap.createBitmap(400, 600, Bitmap.Config.ARGB_8888);
    DisplayLists.replay(frame, new Canvas(replayed), new HashMap<>());
    int differing = 0;
    for (int y = 0; y < 600; y += 5) {
      for (int x = 380; x < 400; x++) {
        if (direct.getPixel(x, y) != replayed.getPixel(x, y)) differing++;
      }
    }
    assertEquals(0, differing);
  }
}
