package ee.schimke.composeai.simulator;

import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Insets;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Point;
import android.graphics.Rect;
import android.graphics.Shader;
import android.hardware.display.DisplayManager;
import android.view.Display;
import android.view.DisplayCutout;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * The default display's cutout, as the emulator's display-cutout overlays emulate one ({@code cmd
 * overlay enable com.android.internal.display.cutout.emulation.<name>}, Developer options ›
 * Simulate a display with a cutout): {@code none}, {@code punch-hole}, {@code tall}, {@code
 * double}, {@code corner} or {@code waterfall}, each the overlay's own path ({@code
 * config_mainBuiltInDisplayCutout}), status bar height and waterfall edges.
 *
 * <p>The cutout reaches the app as a device's does: {@code WindowInsets.getDisplayCutout()} and
 * {@code WindowInsetsCompat.Type.displayCutout()} (bounding rects, safe insets, the path), through
 * {@code SimulatorShadowInsetsState}; {@code Display.getCutout()}; and a status bar at least as
 * tall as the cutout, as the overlays' {@code status_bar_height} makes it. Screenshots and the
 * desktop window draw it filled black ({@code config_fillMainBuiltInDisplayCutout}), as the
 * emulator does, over whatever the app drew there.
 *
 * <p>Set with {@code --cutout <name>} at launch (the {@value #PROPERTY} system property), the
 * {@code display {cutout}} command, or {@code adb shell cmd overlay enable}. Static: the sandbox
 * has one default display.
 */
public final class DisplayCutouts {

  private DisplayCutouts() {}

  /** The system property {@code --cutout} sets: the shape the session starts with. */
  public static final String PROPERTY = "composeai.simulator.cutout";

  /** The emulator's overlay packages, each named {@code <prefix><overlay>}. */
  public static final String OVERLAY_PREFIX = "com.android.internal.display.cutout.emulation.";

  /** One of the emulator's cutout overlays. */
  public enum Shape {
    NONE("none", null, "", 0, 0, 0, 0),
    /**
     * {@code hole}: a camera hole near the top left. The overlay's path is in pixels for a 420 dpi
     * display (a 44px circle in a 136px status bar); here the same shape in dp, so it is the same
     * size on any density.
     */
    PUNCH_HOLE(
        "punch-hole",
        "hole",
        "M 48.762,31.619 A 16.762,16.762 0 0 1 32,48.381 16.762,16.762 0 0 1 15.238,31.619"
            + " 16.762,16.762 0 0 1 32,14.857 16.762,16.762 0 0 1 48.762,31.619 Z @left @dp",
        51.81f,
        28,
        0,
        0),
    /** {@code tall}: a deep notch across the top centre. */
    TALL(
        "tall",
        "tall",
        "M 0,0 L -48, 0 L -44.3940446283, 36.0595537175 C -43.5582133885, 44.4178661152"
            + " -39.6, 48.0 -31.2, 48.0 L 31.2, 48.0 C 39.6, 48.0 43.5582133885, 44.4178661152"
            + " 44.3940446283, 36.0595537175 L 48, 0 Z @dp",
        48,
        28,
        0,
        0),
    /** {@code double}: a notch at the top centre and another at the bottom. */
    DOUBLE(
        "double",
        "double",
        "M 0,0 L -72, 0 L -69.9940446283, 20.0595537175 C -69.1582133885, 28.4178661152"
            + " -65.2, 32.0 -56.8, 32.0 L 56.8, 32.0 C 65.2, 32.0 69.1582133885, 28.4178661152"
            + " 69.9940446283, 20.0595537175 L 72, 0 Z @bottom M 0,0 L -72, 0 L -69.9940446283,"
            + " -20.0595537175 C -69.1582133885, -28.4178661152 -65.2, -32.0 -56.8, -32.0 L 56.8,"
            + " -32.0 C 65.2, -32.0 69.1582133885, -28.4178661152 69.9940446283, -20.0595537175"
            + " L 72, 0 Z @dp",
        48,
        28,
        0,
        0),
    /** {@code corner}: a rounded notch in the top right corner. */
    CORNER("corner", "corner", "M 0,0 L -48, 0 C -48,48 -48,48 0,48 Z @dp @right", 48, 28, 0, 0),
    /**
     * {@code waterfall}: no notch, but screen curving over the long edges (20dp each side), which
     * are insets of their own ({@code DisplayCutout.getWaterfallInsets()}).
     */
    WATERFALL("waterfall", "waterfall", "", 28, 48, 20, 0);

    /** The name the simulator's command and flag take. */
    public final String id;

    /** The emulator overlay's name, after {@link #OVERLAY_PREFIX}; null for none. */
    public final String overlay;

    /** The overlay's {@code config_mainBuiltInDisplayCutout}, in the display's natural rotation. */
    final String spec;

    /** {@code status_bar_height_portrait} / {@code _landscape}, in dp. */
    final float statusBarPortraitDp;

    final float statusBarLandscapeDp;

    /**
     * {@code waterfall_display_left_edge_size} (and right), {@code _top_edge_size} (and bottom).
     */
    final float waterfallSideDp;

    final float waterfallTopDp;

    Shape(
        String id,
        String overlay,
        String spec,
        float statusBarPortraitDp,
        float statusBarLandscapeDp,
        float waterfallSideDp,
        float waterfallTopDp) {
      this.id = id;
      this.overlay = overlay;
      this.spec = spec;
      this.statusBarPortraitDp = statusBarPortraitDp;
      this.statusBarLandscapeDp = statusBarLandscapeDp;
      this.waterfallSideDp = waterfallSideDp;
      this.waterfallTopDp = waterfallTopDp;
    }

    /**
     * The shape [name] names: the simulator's id, the overlay's name or its whole package ({@code
     * hole}, {@code com.android.internal.display.cutout.emulation.tall}), case ignored.
     */
    public static Shape of(String name) {
      String n = name == null ? "" : name.trim().toLowerCase(Locale.ROOT);
      if (n.startsWith(OVERLAY_PREFIX)) n = n.substring(OVERLAY_PREFIX.length());
      if (n.isEmpty() || n.equals("off") || n.equals("false")) return NONE;
      for (Shape shape : values()) {
        if (shape.id.equals(n) || n.equals(shape.overlay) || shape.name().equalsIgnoreCase(n)) {
          return shape;
        }
      }
      if (n.equals("punchhole") || n.equals("punch_hole")) return PUNCH_HOLE;
      throw new IllegalArgumentException(
          "a cutout is none, punch-hole, tall, double, corner or waterfall, not " + name);
    }
  }

  private static volatile Shape current = launchShape();

  /** Bumped on every change: what callers cache a cutout against. */
  private static volatile int generation;

  private static Shape launchShape() {
    try {
      return Shape.of(System.getProperty(PROPERTY));
    } catch (IllegalArgumentException e) {
      return Shape.NONE;
    }
  }

  /** The default display's cutout shape now. */
  public static Shape current() {
    return current;
  }

  /** Whether the default display has a cutout (or waterfall edges). */
  public static boolean active() {
    return current != Shape.NONE;
  }

  private static volatile boolean everActive = current != Shape.NONE;

  /** Whether this session has had a cutout: windows' insets may need theirs taken away. */
  public static boolean everActive() {
    return everActive;
  }

  /** Sets the shape; the caller re-lays out the windows ({@link #relayout}). */
  public static void set(Shape shape) {
    current = shape == null ? Shape.NONE : shape;
    if (current != Shape.NONE) everActive = true;
    generation++;
    cached = null;
  }

  /** Resets to the launch's shape: a fresh session, for tests that share the sandbox. */
  static void reset() {
    set(launchShape());
  }

  /**
   * Has every window lay itself out again, so each gets the window manager's insets (with the
   * cutout, or without it) and the status bar's new height, as a device's windows do when an
   * overlay changes the cutout. On the main thread.
   */
  static void relayout() {
    List<?> roots;
    try {
      Class<?> type =
          Class.forName(
              "android.view.WindowManagerGlobal", true, DisplayCutouts.class.getClassLoader());
      Object global = ReflectionHelpers.callStaticMethod(type, "getInstance");
      roots = ReflectionHelpers.getField(global, "mRoots");
    } catch (ClassNotFoundException | RuntimeException e) {
      return;
    }
    for (Object root : new ArrayList<>(roots)) {
      try {
        ReflectionHelpers.setField(root, "mForceNextWindowRelayout", true);
      } catch (RuntimeException e) {
        // Older: requestLayout alone.
      }
      ReflectionHelpers.callInstanceMethod(root, "requestLayout");
    }
  }

  private static final class Key {
    final Shape shape;
    final int width;
    final int height;
    final float density;
    final int rotation;
    final int generation;
    final DisplayCutout cutout;

    Key(
        Shape shape,
        int width,
        int height,
        float density,
        int rotation,
        int generation,
        DisplayCutout cutout) {
      this.shape = shape;
      this.width = width;
      this.height = height;
      this.density = density;
      this.rotation = rotation;
      this.generation = generation;
      this.cutout = cutout;
    }

    boolean matches(Shape s, int w, int h, float d, int r, int g) {
      return shape == s
          && width == w
          && height == h
          && density == d
          && rotation == r
          && generation == g;
    }
  }

  private static volatile Key cached;

  /** The default display: its real size and rotation, and the app's density. */
  private static Display display() {
    DisplayManager manager =
        RuntimeEnvironment.getApplication().getSystemService(DisplayManager.class);
    return manager == null ? null : manager.getDisplay(Display.DEFAULT_DISPLAY);
  }

  /**
   * The default display's cutout as it is now, rotated with the display, or null when it has none.
   */
  public static DisplayCutout cutout() {
    Shape shape = current;
    if (shape == Shape.NONE) return null;
    Display display = display();
    if (display == null) return null;
    Point size = new Point();
    display.getRealSize(size);
    float density = RuntimeEnvironment.getApplication().getResources().getDisplayMetrics().density;
    return cutout(shape, size.x, size.y, density, display.getRotation());
  }

  /**
   * [shape]'s cutout on a [width] x [height] display (as it is now, turned [rotation] quarter turns
   * from its natural orientation) at [density]; null for none, or when this Android has no way to
   * build one.
   */
  static DisplayCutout cutout(Shape shape, int width, int height, float density, int rotation) {
    if (shape == Shape.NONE) return null;
    int g = generation;
    Key key = cached;
    if (key != null && key.matches(shape, width, height, density, rotation, g)) return key.cutout;
    boolean turned = rotation % 2 == 1;
    int naturalWidth = turned ? height : width;
    int naturalHeight = turned ? width : height;
    DisplayCutout cutout = build(shape, naturalWidth, naturalHeight, density);
    if (cutout != null && rotation != 0) {
      try {
        cutout =
            ReflectionHelpers.callInstanceMethod(
                cutout,
                "getRotated",
                ClassParameter.from(int.class, naturalWidth),
                ClassParameter.from(int.class, naturalHeight),
                ClassParameter.from(int.class, 0),
                ClassParameter.from(int.class, rotation));
      } catch (RuntimeException e) {
        // Upright: better than none.
      }
    }
    cached = new Key(shape, width, height, density, rotation, g, cutout);
    return cutout;
  }

  /** {@code DisplayCutout.fromSpec}, hidden, as the framework builds the built-in cutout. */
  private static DisplayCutout build(Shape shape, int width, int height, float density) {
    Insets waterfall =
        Insets.of(
            px(shape.waterfallSideDp, density),
            px(shape.waterfallTopDp, density),
            px(shape.waterfallSideDp, density),
            px(shape.waterfallTopDp, density));
    for (Method method : DisplayCutout.class.getDeclaredMethods()) {
      if (!method.getName().equals("fromSpec")) continue;
      Class<?>[] types = method.getParameterTypes();
      try {
        method.setAccessible(true);
        Object result;
        if (types.length == 6) {
          result = method.invoke(null, shape.spec, width, height, density, waterfall, null);
        } else if (types.length == 5) {
          result = method.invoke(null, shape.spec, width, height, density, waterfall);
        } else if (types.length == 4) {
          result = method.invoke(null, shape.spec, width, height, density);
        } else {
          continue;
        }
        if (result instanceof DisplayCutout cutout) return cutout;
      } catch (ReflectiveOperationException | RuntimeException e) {
        // Try the next overload.
      }
    }
    return null;
  }

  private static int px(float dp, float density) {
    return Math.round(dp * density);
  }

  /**
   * The status bar's height with this cutout, in pixels, or -1 for the standard one: the overlay's
   * {@code status_bar_height} for the display's orientation, and never less than the cutout's top
   * safe inset.
   */
  public static int statusBarHeightPx() {
    Shape shape = current;
    if (shape == Shape.NONE) return -1;
    Display display = display();
    float density = RuntimeEnvironment.getApplication().getResources().getDisplayMetrics().density;
    boolean landscape = display != null && display.getRotation() % 2 == 1;
    int height = px(landscape ? shape.statusBarLandscapeDp : shape.statusBarPortraitDp, density);
    DisplayCutout cutout = cutout();
    if (cutout != null) height = Math.max(height, cutout.getSafeInsetTop());
    return height;
  }

  /**
   * Robolectric's {@code SystemUi.StatusBarBehavior} [standard], with a cutout's height while there
   * is one: what the simulator's status bar ({@link SystemBars#robolectricStatusBar}) uses.
   */
  static Object statusBarBehavior(Class<?> behavior, Object standard) {
    return Proxy.newProxyInstance(
        behavior.getClassLoader(),
        new Class<?>[] {behavior},
        (proxy, method, args) -> {
          switch (method.getName()) {
            case "calculateSize":
              {
                int height = statusBarHeightPx();
                if (height >= 0 && args != null && (int) args[0] == Display.DEFAULT_DISPLAY) {
                  return height;
                }
                return method.invoke(standard, args);
              }
            case "equals":
              return proxy == args[0];
            case "hashCode":
              return System.identityHashCode(proxy);
            case "toString":
              return "CutoutStatusBar(" + current.id + ")";
            default:
              return method.invoke(standard, args);
          }
        });
  }

  /**
   * Draws the cutout filled black onto a capture of the default display, [width] x [height], as
   * the emulator fills the overlay's cutout ({@code config_fillMainBuiltInDisplayCutout}). A
   * waterfall display has no notch: its curved edges are shaded instead, so a capture shows where
   * content falls off the flat part of the screen.
   */
  public static void draw(Canvas canvas, int width, int height) {
    if (current == Shape.NONE) return;
    DisplayCutout cutout = cutout();
    if (cutout == null) return;
    Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
    paint.setStyle(Paint.Style.FILL);
    paint.setColor(Color.BLACK);
    Path path = path(cutout);
    if (path != null && !path.isEmpty()) {
      canvas.drawPath(path, paint);
    } else {
      for (Rect rect : cutout.getBoundingRects()) canvas.drawRect(rect, paint);
    }
    Insets waterfall = waterfall(cutout);
    if (waterfall != null) shadeEdges(canvas, waterfall, width, height);
  }

  private static void shadeEdges(Canvas canvas, Insets edges, int width, int height) {
    Paint paint = new Paint();
    if (edges.left > 0) {
      paint.setShader(fade(0, 0, edges.left, 0));
      canvas.drawRect(0, 0, edges.left, height, paint);
    }
    if (edges.right > 0) {
      paint.setShader(fade(width, 0, width - edges.right, 0));
      canvas.drawRect(width - edges.right, 0, width, height, paint);
    }
    if (edges.top > 0) {
      paint.setShader(fade(0, 0, 0, edges.top));
      canvas.drawRect(0, 0, width, edges.top, paint);
    }
    if (edges.bottom > 0) {
      paint.setShader(fade(0, height, 0, height - edges.bottom));
      canvas.drawRect(0, height - edges.bottom, width, height, paint);
    }
  }

  /** From the screen's edge, where it curves away, into the flat part. */
  private static Shader fade(float x0, float y0, float x1, float y1) {
    return new LinearGradient(x0, y0, x1, y1, 0x99000000, 0x00000000, Shader.TileMode.CLAMP);
  }

  /** {@code DisplayCutout.getCutoutPath()} (API 31), or null. */
  static Path path(DisplayCutout cutout) {
    try {
      return cutout.getCutoutPath();
    } catch (RuntimeException | LinkageError e) {
      return null;
    }
  }

  /** {@code DisplayCutout.getWaterfallInsets()} (API 30) when any edge is curved, or null. */
  static Insets waterfall(DisplayCutout cutout) {
    try {
      Insets insets = cutout.getWaterfallInsets();
      return insets == null || insets.equals(Insets.NONE) ? null : insets;
    } catch (RuntimeException | LinkageError e) {
      return null;
    }
  }

  /** The cutout's bounding rects, in display pixels: what findings test nodes against. */
  public static List<Rect> boundingRects() {
    DisplayCutout cutout = cutout();
    return cutout == null ? List.of() : new ArrayList<>(cutout.getBoundingRects());
  }

  /** The {@code display} command's {@code cutout} field. */
  public static JSONObject describe() {
    Shape shape = current;
    Protocol.Json json =
        new Protocol.Json()
            .put("name", shape.id)
            .put("overlay", shape.overlay == null ? null : OVERLAY_PREFIX + shape.overlay);
    DisplayCutout cutout = cutout();
    if (cutout != null) {
      JSONArray rects = new JSONArray();
      for (Rect rect : cutout.getBoundingRects()) rects.put(rect(rect));
      json.put("boundingRects", rects)
          .put(
              "safeInsets",
              new Protocol.Json()
                  .put("left", cutout.getSafeInsetLeft())
                  .put("top", cutout.getSafeInsetTop())
                  .put("right", cutout.getSafeInsetRight())
                  .put("bottom", cutout.getSafeInsetBottom())
                  .object());
      Insets waterfall = waterfall(cutout);
      if (waterfall != null) {
        json.put(
            "waterfallInsets",
            new Protocol.Json()
                .put("left", waterfall.left)
                .put("top", waterfall.top)
                .put("right", waterfall.right)
                .put("bottom", waterfall.bottom)
                .object());
      }
      json.put("statusBarHeightPx", statusBarHeightPx());
    }
    return json.object();
  }

  private static JSONObject rect(Rect rect) {
    return new Protocol.Json()
        .put("left", rect.left)
        .put("top", rect.top)
        .put("right", rect.right)
        .put("bottom", rect.bottom)
        .object();
  }

  /** The names, for usage text and errors. */
  public static String names() {
    StringBuilder names = new StringBuilder();
    for (Shape shape : Shape.values()) {
      if (names.length() > 0) names.append(" | ");
      names.append(shape.id);
    }
    return names.toString();
  }
}
