package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.shadows.SimulatorShadowSurfaceView;
import android.app.Activity;
import android.app.Application;
import android.content.res.Configuration;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.DisplayMetrics;
import android.view.Display;
import android.view.InputDevice;
import android.view.InputEvent;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.Surface;
import android.view.View;
import android.view.WindowManager;
import java.awt.Dimension;
import java.awt.Graphics;
import java.awt.GraphicsEnvironment;
import java.awt.Window;
import java.awt.event.MouseAdapter;
import java.awt.event.MouseEvent;
import java.awt.event.WindowAdapter;
import java.awt.event.WindowEvent;
import java.awt.image.BufferedImage;
import java.awt.image.DataBufferInt;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.FutureTask;
import javax.swing.JFrame;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import javax.swing.WindowConstants;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowDisplayManager;
import org.robolectric.shadows.ShadowLooper;
import org.robolectric.shadows.ShadowPixelCopy;
import org.robolectric.shadows.ShadowView;
import org.robolectric.simulator.KeyboardHandler;
import org.robolectric.simulator.SimulatorPanelRegistry;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * More than one display. Robolectric keeps a list of displays and builds an activity's context on
 * the display its {@code ActivityOptions} name, but draws every window into one screenshot and
 * sends every touch to whichever window is on top, whatever its display. This class adds and
 * removes displays as a device's display manager does ({@code DisplayListener.onDisplayAdded} and
 * the rest reach the app, and {@code DISPLAY_CATEGORY_PRESENTATION} finds an external or virtual
 * one), and gives each display its own picture and its own input: {@link #capture} composes only
 * the windows on one display, {@link #inject} dispatches only to them, and {@link
 * SimulatorShadowUiAutomation} makes Robolectric's own window and screenshots the default
 * display's alone. With a screen, each secondary display gets a window of its own, titled with its
 * name, that takes the mouse and keyboard; closing it unplugs the display.
 *
 * <p>Runs on the main thread, inside the sandbox, except where noted.
 */
public final class Displays {

  /** {@code Display.TYPE_*}, hidden. */
  private static final int TYPE_INTERNAL = 1;

  private static final int TYPE_EXTERNAL = 2;
  private static final int TYPE_VIRTUAL = 5;

  /** {@code Display.FLAG_REAR}, hidden (API 34). */
  private static final int FLAG_REAR = 1 << 13;

  private static final long WINDOW_FRAME_MS = 50;

  /** The session's instance, for {@link SimulatorShadowUiAutomation}. */
  private static volatile Displays current;

  /** The display a person last focused a window of, which their key presses go to. */
  private static volatile int focusedDisplay = Display.DEFAULT_DISPLAY;

  private final Application app;
  private final Navigator navigator;
  private final Protocol protocol;
  private final Map<Integer, DisplaySpec> added = new LinkedHashMap<>();
  private final Map<Integer, DisplayWindow> windows = new HashMap<>();
  private final boolean headless = GraphicsEnvironment.isHeadless();
  private long lastFrame;
  private int uniqueIds;

  Displays(Application app, Navigator navigator, Protocol protocol) {
    this.app = app;
    this.navigator = navigator;
    this.protocol = protocol;
    current = this;
  }

  /** Adds the launch's displays ({@code --display}), before the launcher activity starts. */
  void start() {
    for (DisplaySpec spec : DisplaySpec.parseAll(System.getProperty(DisplaySpec.PROPERTY))) {
      add(spec);
    }
    // The connected glasses' display is the app's (a virtual device's), not one added here: it
    // gets a window all the same, as the AI glasses emulator shows its own beside the phone's.
    int glasses = ProjectedGlasses.displayId();
    if (glasses >= 0 && !windows.containsKey(glasses)) {
      // Closed on Swing's thread: the window map is the simulator thread's, as unplug() keeps it.
      openWindow(
          glasses,
          "Glasses — display " + glasses,
          () -> new Handler(Looper.getMainLooper()).post(() -> closeWindow(glasses)));
    }
  }

  /** The control-channel commands this class owns, or null when [name] is not one of them. */
  JSONObject command(String name, JSONObject c) throws JSONException {
    if (!name.equals("displays")) return null;
    String action = c.optString("action", c.optString("value", "list"));
    switch (action) {
      case "list":
        return new Protocol.Json().put("displays", list()).object();
      case "add":
        {
          int id = add(spec(c, null));
          return describe(id);
        }
      case "remove":
        return remove(id(c));
      case "change":
        {
          int id = id(c);
          DisplaySpec was = added.get(id);
          if (was == null) throw new IllegalArgumentException("display " + id + " was not added");
          change(id, spec(c, was));
          return describe(id);
        }
      default:
        throw new IllegalArgumentException(
            "unknown displays action " + action + " (list, add, remove, change)");
    }
  }

  static boolean changesUi(String name) {
    return name.equals("displays");
  }

  /** The display a command names with {@code display}, checked; the default display without. */
  int target(JSONObject c) {
    if (!c.has("display")) return Display.DEFAULT_DISPLAY;
    int id = c.optInt("display", -1);
    if (id < 0 || display(id) == null) {
      throw new IllegalArgumentException("no display " + c.opt("display") + " (see displays)");
    }
    return id;
  }

  private static int id(JSONObject c) throws JSONException {
    return c.has("id") && !c.has("display") ? c.getInt("id") : c.getInt("display");
  }

  private static DisplaySpec spec(JSONObject c, DisplaySpec base) {
    String density = null;
    if (c.has("density")) {
      Object d = c.opt("density");
      density = d instanceof Number ? ((Number) d).intValue() + "dpi" : d.toString();
    }
    String name = c.optString("name", null);
    String type = c.optString("type", null);
    Integer widthDp = c.has("widthDp") ? c.optInt("widthDp") : null;
    Integer heightDp = c.has("heightDp") ? c.optInt("heightDp") : null;
    String qualifiers = c.optString("qualifiers", null);
    return base == null
        ? DisplaySpec.of(name, type, widthDp, heightDp, density, qualifiers)
        : base.changed(name, type, widthDp, heightDp, density, qualifiers);
  }

  // ---------------------------------------------------------------------------------------------
  // The display manager

  /**
   * Adds [spec] as a new display and returns its id. The app's display listeners hear of it
   * before this returns.
   */
  int add(DisplaySpec spec) {
    Object info = displayInfo(spec);
    int id =
        ReflectionHelpers.callInstanceMethod(
            shadowDisplayManagerGlobal(),
            "addDisplay",
            ClassParameter.from(displayInfoClass(), info));
    added.put(id, spec);
    ShadowLooper.shadowMainLooper().idle();
    openWindow(id);
    protocol.event(
        "display", new Protocol.Json().put("state", "added").put("display", describe(id)).object());
    return id;
  }

  private JSONObject remove(int id) {
    if (!added.containsKey(id)) {
      throw new IllegalArgumentException("display " + id + " was not added");
    }
    JSONObject was = describe(id);
    // A device moves a removed display's tasks to the default display, or finishes them; here they
    // finish, as an app that closes its secondary-screen activity would see on a private display.
    JSONArray finished = navigator.finishOn(id);
    ShadowDisplayManager.removeDisplay(id);
    added.remove(id);
    gestureTargets.remove(id);
    if (focusedDisplay == id) focusedDisplay = Display.DEFAULT_DISPLAY;
    ShadowLooper.shadowMainLooper().idle();
    closeWindow(id);
    JSONObject result = new Protocol.Json().put("removed", was).put("finished", finished).object();
    protocol.event("display", new Protocol.Json().put("state", "removed").put("id", id).object());
    return result;
  }

  private void change(int id, DisplaySpec spec) {
    Object info = displayInfo(spec);
    ReflectionHelpers.setField(info, "displayId", id);
    ReflectionHelpers.callInstanceMethod(
        shadowDisplayManagerGlobal(),
        "changeDisplay",
        ClassParameter.from(int.class, id),
        ClassParameter.from(displayInfoClass(), info));
    added.put(id, spec);
    ShadowLooper.shadowMainLooper().idle();
    navigator.displayChanged(id);
    resizeWindow(id);
  }

  /** A {@code DisplayInfo} for [spec]: Robolectric's from the qualifiers, then type and flags. */
  private Object displayInfo(DisplaySpec spec) {
    int type;
    int flags;
    switch (spec.kind) {
      case VIRTUAL:
        type = TYPE_VIRTUAL;
        flags = Display.FLAG_PRESENTATION;
        break;
      case REAR:
        type = TYPE_INTERNAL;
        flags = FLAG_REAR;
        break;
      default:
        type = TYPE_EXTERNAL;
        flags =
            Display.FLAG_PRESENTATION
                | Display.FLAG_SECURE
                | Display.FLAG_SUPPORTS_PROTECTED_BUFFERS;
    }
    Object info =
        ReflectionHelpers.callStaticMethod(
            ShadowDisplayManager.class,
            "createDisplayInfo",
            ClassParameter.from(String.class, spec.qualifiers),
            ClassParameter.from(Integer.class, null),
            ClassParameter.from(String.class, spec.name),
            ClassParameter.from(int.class, type));
    ReflectionHelpers.setField(info, "flags", flags);
    // Robolectric names every display "screen0"; the framework keys displays by it.
    String uniqueId = "simulator:" + spec.kind.label() + ":" + uniqueIds++;
    ReflectionHelpers.setField(info, "uniqueId", uniqueId);
    if (spec.kind == DisplaySpec.Kind.VIRTUAL) {
      ReflectionHelpers.setField(info, "ownerPackageName", app.getPackageName());
    }
    return info;
  }

  private static Class<?> displayInfoClass() {
    try {
      return Class.forName("android.view.DisplayInfo", false, Displays.class.getClassLoader());
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Object shadowDisplayManagerGlobal() {
    try {
      Class<?> global =
          Class.forName(
              "android.hardware.display.DisplayManagerGlobal",
              true,
              Displays.class.getClassLoader());
      return Shadow.extract(ReflectionHelpers.callStaticMethod(global, "getInstance"));
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
  }

  private Display display(int id) {
    return app.getSystemService(DisplayManager.class).getDisplay(id);
  }

  JSONArray list() {
    JSONArray array = new JSONArray();
    for (Display d : app.getSystemService(DisplayManager.class).getDisplays()) {
      array.put(describe(d.getDisplayId()));
    }
    return array;
  }

  JSONObject describe(int id) {
    Display d = display(id);
    if (d == null) throw new IllegalArgumentException("no display " + id);
    DisplayMetrics metrics = new DisplayMetrics();
    d.getRealMetrics(metrics);
    DisplaySpec spec = added.get(id);
    String kind;
    if (id == Display.DEFAULT_DISPLAY) kind = "default";
    else if (spec != null) kind = spec.kind.label();
    else kind = typeOf(d) == TYPE_VIRTUAL ? "virtual" : "other";
    JSONArray flags = new JSONArray();
    if ((d.getFlags() & Display.FLAG_PRESENTATION) != 0) flags.put("presentation");
    if ((d.getFlags() & Display.FLAG_PRIVATE) != 0) flags.put("private");
    if ((d.getFlags() & Display.FLAG_SECURE) != 0) flags.put("secure");
    if ((d.getFlags() & FLAG_REAR) != 0) flags.put("rear");
    float density = metrics.density == 0 ? 1 : metrics.density;
    Set<Object> hidden = navigator.hiddenWindowTokens();
    int windowCount = roots(id, hidden).size();
    return new Protocol.Json()
        .put("id", id)
        .put("name", d.getName())
        .put("type", kind)
        .put("flags", flags)
        .put("width", metrics.widthPixels)
        .put("height", metrics.heightPixels)
        .put("widthDp", Math.round(metrics.widthPixels / density))
        .put("heightDp", Math.round(metrics.heightPixels / density))
        .put("densityDpi", metrics.densityDpi)
        .put("state", d.getState() == Display.STATE_ON ? "on" : "off")
        .put("added", spec != null ? "simulator" : id == Display.DEFAULT_DISPLAY ? "device" : "app")
        .put("windows", windowCount)
        .put("activities", navigator.activitiesOn(id))
        .object();
  }

  private static int typeOf(Display d) {
    try {
      return ReflectionHelpers.callInstanceMethod(d, "getType");
    } catch (RuntimeException e) {
      return 0;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Activities on a display

  /**
   * The configuration of an activity on display [id], with its metrics in [metrics]: the
   * application's (locale, night mode, font scale) with the display's size, density, orientation
   * and window bounds, as a device's window manager gives an activity it places there. Robolectric
   * builds a secondary-display activity's context but keeps the default display's configuration.
   */
  static Configuration configurationOf(int id, DisplayMetrics metrics) {
    Application app = org.robolectric.RuntimeEnvironment.getApplication();
    Display display = app.getSystemService(DisplayManager.class).getDisplay(id);
    if (display == null) throw new IllegalArgumentException("no display " + id);
    display.getRealMetrics(metrics);
    Configuration config = new Configuration(app.getResources().getConfiguration());
    float density = metrics.density == 0 ? 1 : metrics.density;
    int widthDp = Math.round(metrics.widthPixels / density);
    int heightDp = Math.round(metrics.heightPixels / density);
    config.densityDpi = metrics.densityDpi;
    config.screenWidthDp = widthDp;
    config.screenHeightDp = heightDp;
    config.smallestScreenWidthDp = Math.min(widthDp, heightDp);
    config.orientation =
        widthDp > heightDp
            ? Configuration.ORIENTATION_LANDSCAPE
            : Configuration.ORIENTATION_PORTRAIT;
    config.screenLayout =
        (config.screenLayout
                & ~(Configuration.SCREENLAYOUT_SIZE_MASK | Configuration.SCREENLAYOUT_LONG_MASK))
            | DisplayGeometry.screenLayout(widthDp, heightDp);
    Object window = ReflectionHelpers.getField(config, "windowConfiguration");
    Rect bounds = new Rect(0, 0, metrics.widthPixels, metrics.heightPixels);
    for (String setter : new String[] {"setBounds", "setAppBounds", "setMaxBounds"}) {
      ReflectionHelpers.callInstanceMethod(
          window, setter, ClassParameter.from(Rect.class, new Rect(bounds)));
    }
    return config;
  }

  /**
   * Gives [activity], attached on display [id] and not yet created, that display's configuration
   * ({@link #configurationOf}), so its resources, {@code getDisplay()} and layout see the display
   * it is on.
   */
  static void placeOn(Activity activity, int id) {
    synchronized (launchedOn) {
      launchedOn.put(activity, id);
    }
    if (id == Display.DEFAULT_DISPLAY) return;
    DisplayMetrics metrics = new DisplayMetrics();
    Configuration config = configurationOf(id, metrics);
    activity.getResources().updateConfiguration(config, metrics);
    ReflectionHelpers.setField(activity, "mCurrentConfig", new Configuration(config));
  }

  /**
   * Whether display [id] has no touchscreen, so its windows start out of touch mode: the glasses'
   * display, a TV's, and a car's when its touchscreen is off ({@link #setCarTouchscreen}). A car's
   * panel is a touchscreen by default, as the AAOS emulator's is, and starts in touch mode as a
   * phone's does.
   */
  public static boolean untouched(int id) {
    if (GlassesTouchpad.isGlassesDisplay(id)) return true;
    if (id != Display.DEFAULT_DISPLAY) return false;
    FormFactor formFactor = FormFactor.current();
    return formFactor == FormFactor.TV || (formFactor == FormFactor.CAR && !carTouchscreen);
  }

  /** Whether the car's display is a touchscreen: the car panel's Touchscreen toggle. */
  private static volatile boolean carTouchscreen = true;

  /** Whether the car's display is a touchscreen (the default) rather than rotary-only. */
  public static boolean carTouchscreen() {
    return carTouchscreen;
  }

  /**
   * Turns the car's touchscreen on or off. Off, as in a car with a rotary controller alone, the
   * default display's windows leave touch mode, so each focuses its default view and shows it
   * focused, and new windows start out of touch mode. On, they return to touch mode, as a touch
   * puts them.
   */
  public static void setCarTouchscreen(boolean touchscreen) throws Exception {
    carTouchscreen = touchscreen;
    if (Looper.myLooper() != Looper.getMainLooper()) {
      FutureTask<Void> task =
          new FutureTask<>(
              () -> {
                applyCarTouchscreen(touchscreen);
                return null;
              });
      new Handler(Looper.getMainLooper()).post(task);
      task.get();
      return;
    }
    applyCarTouchscreen(touchscreen);
  }

  private static void applyCarTouchscreen(boolean touchscreen) {
    // Every window on the display, a stopped activity's too: touch mode is the display's, so a
    // window brought back later shows the mode the toggle left.
    for (Root root : roots(Display.DEFAULT_DISPLAY, Collections.emptySet())) {
      if (!root.focusable()) continue;
      if (touchscreen) {
        if (!root.view.isInTouchMode()) enterTouchMode(root);
      } else if (root.view.isInTouchMode()) {
        leaveTouchMode(root);
      }
    }
  }

  /** The display each activity was launched on, as {@link #placeOn} placed it. */
  private static final java.util.Map<Activity, Integer> launchedOn = new java.util.WeakHashMap<>();

  /** The display [activity] was launched on; the default display for one not placed. */
  static int launchedOn(Activity activity) {
    synchronized (launchedOn) {
      Integer id = launchedOn.get(activity);
      return id != null ? id : Display.DEFAULT_DISPLAY;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // Windows on a display

  /** One window, as {@code ShadowUiAutomation} sees it, on one display. */
  private static final class Root {
    final Object impl;
    final View view;
    final WindowManager.LayoutParams params;
    final int index;
    final Point location = new Point();

    Root(Object impl, View view, WindowManager.LayoutParams params, int index) {
      this.impl = impl;
      this.view = view;
      this.params = params;
      this.index = index;
      int[] xy = new int[2];
      view.getLocationOnScreen(xy);
      location.set(xy[0], xy[1]);
    }

    boolean has(int flag) {
      return (params.flags & flag) == flag;
    }

    boolean touchable() {
      return !has(WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE);
    }

    boolean focusable() {
      return !has(WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE);
    }

    boolean touchModal() {
      return focusable() && !has(WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL);
    }

    boolean visible() {
      return view.getVisibility() == View.VISIBLE && view.getWidth() > 0 && view.getHeight() > 0;
    }

    boolean inside(MotionEvent event) {
      int i = event.getActionIndex();
      return event.getX(i) >= location.x
          && event.getX(i) <= location.x + view.getWidth()
          && event.getY(i) >= location.y
          && event.getY(i) <= location.y + view.getHeight();
    }
  }

  /** The focused window on display [id], the one a device sends keys and Back to; or null. */
  static View focusedWindow(int id) {
    for (Root root : roots(id, hidden())) {
      if (root.focusable()) return root.view;
    }
    return null;
  }

  /**
   * The active window on display [id], as an accessibility service sees it: the top-most visible
   * focusable window of the activities and dialogs showing, in the simulator's back-stack order
   * (Robolectric's own choice ignores which activity {@link Navigator} keeps in front). Null when
   * none shows.
   */
  public static View activeWindow(int id) {
    for (Root root : roots(id, hidden())) {
      if (root.focusable() && root.visible() && root.view.isShown()) return root.view;
    }
    return null;
  }

  /** The windows showing on display [id], top-most first. On the main thread. */
  public static List<View> windows(int id) {
    List<View> views = new ArrayList<>();
    for (Root root : roots(id, hidden())) views.add(root.view);
    return views;
  }

  /** Whether an input method's window (the simulator's keyboard) shows on display [id]. */
  static boolean keyboardShown(int id) {
    for (Root root : roots(id, hidden())) {
      if (root.params.type == WindowManager.LayoutParams.TYPE_INPUT_METHOD
          && root.visible()
          && root.view.isShown()) {
        return true;
      }
    }
    return false;
  }

  /** A window as an accessibility service is told of it: see {@link #accessibilityWindows}. */
  public record AccessibleWindow(
      View view, int type, CharSequence title, android.graphics.Rect bounds, boolean active) {}

  /**
   * The windows an accessibility service lists on display [id], top-most first: those showing, down
   * to the first that takes every touch (a dialog, a menu, an activity), which hides what is under
   * it from the service as on a device. On the main thread.
   */
  public static List<AccessibleWindow> accessibilityWindows(int id) {
    List<AccessibleWindow> windows = new ArrayList<>();
    View active = activeWindow(id);
    for (Root root : roots(id, hidden())) {
      if (!root.visible() || !root.view.isShown()) continue;
      // Neither touched nor focused: a toast's window, an overlay that only draws.
      if (!root.touchable() && root.view != active) continue;
      windows.add(
          new AccessibleWindow(
              root.view,
              root.params.type,
              root.params.getTitle(),
              new android.graphics.Rect(
                  root.location.x,
                  root.location.y,
                  root.location.x + root.view.getWidth(),
                  root.location.y + root.view.getHeight()),
              root.view == active));
      if (root.touchable() && root.touchModal()) break;
    }
    return windows;
  }

  /**
   * The {@code OnBackInvokedCallback} a device's {@code ViewRootImpl} would hand Back to on display
   * [id]: the focused window's top callback, when that window opted in to the callback API (API 33+
   * with {@code android:enableOnBackInvokedCallback}, or by default from targetSdk 36). Null when
   * it did not, so Back reaches it as {@code KEYCODE_BACK}, or when it registered none.
   */
  static Object backCallback(int id) {
    if (android.os.Build.VERSION.SDK_INT < 33) return null;
    for (Root root : roots(id, hidden())) {
      if (!root.focusable()) continue;
      try {
        Object dispatcher =
            ReflectionHelpers.callInstanceMethod(root.impl, "getOnBackInvokedDispatcher");
        if (dispatcher == null) return null;
        boolean enabled;
        try {
          enabled =
              ReflectionHelpers.callInstanceMethod(dispatcher, "isOnBackInvokedCallbackEnabled");
        } catch (RuntimeException noInstanceMethod) {
          // API 33 has only the static form, which reads the window's context.
          enabled =
              ReflectionHelpers.callStaticMethod(
                  dispatcher.getClass(),
                  "isOnBackInvokedCallbackEnabled",
                  ClassParameter.from(android.content.Context.class, root.view.getContext()));
        }
        return enabled ? ReflectionHelpers.callInstanceMethod(dispatcher, "getTopCallback") : null;
      } catch (RuntimeException e) {
        // A platform without these hidden methods: Back goes in as the key, as it always did.
        return null;
      }
    }
    return null;
  }

  /** The display a window's root view is on; a window not yet attached counts as the default. */
  static int displayOf(View root) {
    Display d = root.getDisplay();
    return d == null ? Display.DEFAULT_DISPLAY : d.getDisplayId();
  }

  /**
   * The windows on display [id], top-most first, as Robolectric orders them: by window type, then
   * the latest added. A window whose token is in [hidden] (a stopped activity's, and its dialogs
   * and popups) is left out.
   */
  private static List<Root> roots(int id, Set<Object> hidden) {
    Object global;
    try {
      global =
          ReflectionHelpers.callStaticMethod(
              Class.forName(
                  "android.view.WindowManagerGlobal", true, Displays.class.getClassLoader()),
              "getInstance");
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
    List<?> impls = asList(ReflectionHelpers.getField(global, "mRoots"));
    List<?> params = asList(ReflectionHelpers.getField(global, "mParams"));
    List<Root> roots = new ArrayList<>();
    for (int i = 0; i < Math.min(impls.size(), params.size()); i++) {
      Object impl = impls.get(i);
      View view = ReflectionHelpers.callInstanceMethod(impl, "getView");
      if (view == null || displayOf(view) != id) continue;
      Activity owner = ownerActivityOf(view.getContext());
      if (owner != null && owner.isDestroyed()) continue;
      WindowManager.LayoutParams p = (WindowManager.LayoutParams) params.get(i);
      // A stopped activity's window, and its dialogs and popups, which share its token.
      if (hidden.contains(view.getApplicationWindowToken())
          || (p.token != null && hidden.contains(p.token))) {
        continue;
      }
      roots.add(new Root(impl, view, p, i));
    }
    roots.sort(
        Comparator.comparingInt((Root r) -> r.params.type)
            .reversed()
            .thenComparing(Comparator.comparingInt((Root r) -> r.index).reversed()));
    return roots;
  }

  /**
   * Removes every window still registered in {@code WindowManagerGlobal} that belongs to
   * [activity] (its own decor view and any undismissed dialogs or popups), matching Android's
   * {@code ActivityThread.handleDestroyActivity -> WindowManagerGlobal.closeAll}. Without this, a
   * leaked dialog from a failed test stays top-most and focused in {@code WindowManagerGlobal} and
   * hijacks Espresso's root picker for every subsequent test.
   */
  static void closeWindowsFor(
      Activity activity, View decor, Object attrToken, Object appToken) {
    Object global;
    try {
      global =
          ReflectionHelpers.callStaticMethod(
              Class.forName(
                  "android.view.WindowManagerGlobal", true, Displays.class.getClassLoader()),
              "getInstance");
    } catch (ClassNotFoundException | RuntimeException e) {
      return;
    }
    List<?> views = asList(ReflectionHelpers.getField(global, "mViews"));
    List<?> params = asList(ReflectionHelpers.getField(global, "mParams"));
    List<View> toRemove = new ArrayList<>();
    for (int i = 0; i < Math.min(views.size(), params.size()); i++) {
      Object v = views.get(i);
      if (!(v instanceof View view)) continue;
      WindowManager.LayoutParams p = (WindowManager.LayoutParams) params.get(i);
      boolean matches =
          view == decor
              || (attrToken != null && (p.token == attrToken || view.getApplicationWindowToken() == attrToken))
              || (appToken != null && (p.token == appToken || view.getApplicationWindowToken() == appToken))
              || ownerActivityOf(view.getContext()) == activity;
      if (matches) {
        toRemove.add(view);
      }
    }
    for (View view : toRemove) {
      try {
        ReflectionHelpers.callInstanceMethod(
            global,
            "removeView",
            ClassParameter.from(View.class, view),
            ClassParameter.from(boolean.class, true));
      } catch (RuntimeException ignored) {
        // Already detached or mid-removal.
      }
    }
  }

  /** Unwraps {@link android.content.ContextWrapper}s to find the owning {@link Activity}, if any. */
  static Activity ownerActivityOf(android.content.Context context) {
    int depth = 0;
    while (context instanceof android.content.ContextWrapper && depth++ < 16) {
      if (context instanceof Activity activity) return activity;
      android.content.Context base = ((android.content.ContextWrapper) context).getBaseContext();
      if (base == context) break;
      context = base;
    }
    return context instanceof Activity activity ? activity : null;
  }

  private static List<?> asList(Object value) {
    if (value instanceof Object[]) return Arrays.asList((Object[]) value);
    if (value instanceof List) return new ArrayList<>((List<?>) value);
    return Collections.emptyList();
  }

  private static Set<Object> hidden() {
    Displays displays = current;
    return displays == null ? Collections.emptySet() : displays.navigator.hiddenWindowTokens();
  }

  /**
   * A picture of display [id]: each visible window on it drawn where it sits, bottom-most first,
   * on a bitmap the display's size. On the main thread, or handed to it.
   */
  public static Bitmap capture(int id) throws Exception {
    if (!ShadowView.useRealGraphics()) return null;
    if (Looper.myLooper() != Looper.getMainLooper()) {
      FutureTask<Bitmap> task = new FutureTask<>(() -> capture(id));
      new Handler(Looper.getMainLooper()).post(task);
      return task.get();
    }
    Display display =
        org.robolectric.RuntimeEnvironment.getApplication()
            .getSystemService(DisplayManager.class)
            .getDisplay(id);
    if (display == null) throw new IllegalArgumentException("no display " + id);
    Point size = new Point();
    display.getRealSize(size);
    if (SimulatorHooks.spatialDisplayActive(id)) {
      Bitmap spatial = SimulatorHooks.spatialCapture(id, size.x, size.y);
      if (spatial != null) return spatial;
    }
    Bitmap screen = Bitmap.createBitmap(size.x, size.y, Bitmap.Config.ARGB_8888);
    List<Root> roots = roots(id, hidden());
    Collections.reverse(roots);
    Canvas canvas = null;
    Paint paint = null;
    boolean wallpaper = false;
    boolean drawnAny = false;
    for (Root root : roots) {
      if (!root.visible()) continue;
      if (!wallpaper && id == Display.DEFAULT_DISPLAY && Wallpaper.shownBehind(root.params)) {
        // Under the lowest window that shows it, as the wallpaper window sits under a launcher's.
        wallpaper = true;
        if (canvas == null) canvas = new Canvas(screen);
        Wallpaper.draw(root.view.getContext(), canvas, size.x, size.y);
        drawnAny = true;
      }
      if (root.has(WindowManager.LayoutParams.FLAG_DIM_BEHIND)) {
        float dim = Math.max(0f, Math.min(1f, root.params.dimAmount));
        if (dim > 0f) {
          if (canvas == null) canvas = new Canvas(screen);
          canvas.drawColor(Color.argb(Math.round(dim * 255f), 0, 0, 0));
          drawnAny = true;
        }
      }
      // A SurfaceView's surface goes under its window (or over it, set on top).
      List<SimulatorShadowSurfaceView.Frame> surfaces =
          SimulatorShadowSurfaceView.frames(root.view);
      if (!drawnAny
          && surfaces.isEmpty()
          && root.location.x == 0
          && root.location.y == 0
          && root.view.getWidth() == size.x
          && root.view.getHeight() == size.y) {
        // Common single-window case: draw straight into `screen`, skipping a second full-screen
        // Bitmap allocation and software alpha-blend blit onto an empty transparent destination.
        draw(screen, root);
        drawnAny = true;
        continue;
      }
      if (canvas == null) canvas = new Canvas(screen);
      if (paint == null) paint = new Paint();
      Bitmap window =
          Bitmap.createBitmap(root.view.getWidth(), root.view.getHeight(), Bitmap.Config.ARGB_8888);
      draw(window, root);
      SimulatorShadowSurfaceView.drawFrames(
          canvas, root.view, root.location.x, root.location.y, surfaces, false);
      canvas.drawBitmap(window, root.location.x, root.location.y, paint);
      SimulatorShadowSurfaceView.drawFrames(
          canvas, root.view, root.location.x, root.location.y, surfaces, true);
      window.recycle();
      drawnAny = true;
    }
    if (id == Display.DEFAULT_DISPLAY && DisplayCutouts.active()) {
      // Over every window, as the emulator fills its overlay's cutout black.
      DisplayCutouts.draw(canvas != null ? canvas : new Canvas(screen), size.x, size.y);
    }
    return screen;
  }

  /**
   * Display [id]'s windows drawn onto [canvas] as {@link #capture} composes them, bottom-most first,
   * each view with {@link View#draw} rather than read back from its surface: a recording canvas
   * ({@link DisplayListCanvas}) sees their drawing as calls, not pixels. On the main thread, or
   * handed to it; the display's size.
   */
  public static Point drawInto(int id, Canvas canvas) throws Exception {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      FutureTask<Point> task = new FutureTask<>(() -> drawInto(id, canvas));
      new Handler(Looper.getMainLooper()).post(task);
      return task.get();
    }
    Display display =
        org.robolectric.RuntimeEnvironment.getApplication()
            .getSystemService(DisplayManager.class)
            .getDisplay(id);
    if (display == null) throw new IllegalArgumentException("no display " + id);
    Point size = new Point();
    display.getRealSize(size);
    List<Root> roots = roots(id, hidden());
    Collections.reverse(roots);
    boolean wallpaper = false;
    for (Root root : roots) {
      if (!root.visible()) continue;
      if (!wallpaper && id == Display.DEFAULT_DISPLAY && Wallpaper.shownBehind(root.params)) {
        wallpaper = true;
        Wallpaper.draw(root.view.getContext(), canvas, size.x, size.y);
      }
      if (root.has(WindowManager.LayoutParams.FLAG_DIM_BEHIND)) {
        float dim = Math.max(0f, Math.min(1f, root.params.dimAmount));
        if (dim > 0f) canvas.drawColor(Color.argb(Math.round(dim * 255f), 0, 0, 0));
      }
      List<SimulatorShadowSurfaceView.Frame> surfaces =
          SimulatorShadowSurfaceView.frames(root.view);
      SimulatorShadowSurfaceView.drawFrames(
          canvas, root.view, root.location.x, root.location.y, surfaces, false);
      ShadowView shadow = Shadow.extract(root.view);
      ReflectionHelpers.callInstanceMethod(
          shadow, "setDrawingTime", ClassParameter.from(long.class, SystemClock.uptimeMillis()));
      // Each window in a layer of its own, as capture draws it into a bitmap of its own: a clear
      // in one window clears that window, not the ones beneath it.
      int saved = canvas.save();
      canvas.translate(root.location.x, root.location.y);
      canvas.clipRect(0, 0, root.view.getWidth(), root.view.getHeight());
      canvas.saveLayer(0, 0, root.view.getWidth(), root.view.getHeight(), null);
      // A recording has no layers: where the window clears itself, its surfaces beneath are drawn
      // again, as they show through it on the device.
      DisplayListCanvas recording =
          canvas instanceof DisplayListCanvas r && !surfaces.isEmpty() ? r : null;
      if (recording != null) {
        recording.beneath(
            c ->
                SimulatorShadowSurfaceView.drawFrames(
                    c, root.view, root.location.x, root.location.y, surfaces, false));
      }
      try {
        root.view.draw(canvas);
      } finally {
        if (recording != null) recording.beneath(null);
      }
      canvas.restoreToCount(saved);
      SimulatorShadowSurfaceView.drawFrames(
          canvas, root.view, root.location.x, root.location.y, surfaces, true);
    }
    // Over every window, as capture draws it: the display's cutout.
    if (id == Display.DEFAULT_DISPLAY && DisplayCutouts.active()) {
      DisplayCutouts.draw(canvas, size.x, size.y);
    }
    return size;
  }

  /**
   * Draws {@code view} into {@code bitmap}, reading its {@code ViewRootImpl} surface under real
   * draw traversals when attached as a window root, or falling back to {@link View#draw}. Used by
   * the Full Space XR compositor ({@code :simulator-xr}) to render live panel windows into 3D.
   */
  public static void drawWindowView(View view, Bitmap bitmap) {
    if (view == null || bitmap == null) return;
    for (Root root : roots(displayOf(view), Collections.emptySet())) {
      if (root.view == view) {
        draw(bitmap, root);
        return;
      }
    }
    ShadowView shadow = Shadow.extract(view);
    ReflectionHelpers.callInstanceMethod(
        shadow, "setDrawingTime", ClassParameter.from(long.class, SystemClock.uptimeMillis()));
    view.draw(new Canvas(bitmap));
  }

  /** As {@code ShadowUiAutomation} draws a window: from its surface, under real draw traversals. */
  private static void draw(Bitmap bitmap, Root root) {
    ShadowView shadow = Shadow.extract(root.view);
    ReflectionHelpers.callInstanceMethod(
        shadow, "setDrawingTime", ClassParameter.from(long.class, SystemClock.uptimeMillis()));
    Surface surface = ReflectionHelpers.getField(root.impl, "mSurface");
    boolean traversals =
        ReflectionHelpers.callStaticMethod(ShadowView.class, "areRealDrawTraversalsEnabled");
    if (traversals && surface != null && surface.isValid()) {
      int[] xy = new int[2];
      root.view.getLocationInSurface(xy);
      Rect bounds =
          new Rect(xy[0], xy[1], xy[0] + root.view.getWidth(), xy[1] + root.view.getHeight());
      try {
        ReflectionHelpers.callStaticMethod(
            ShadowPixelCopy.class,
            "captureImageFromSurface",
            ClassParameter.from(Surface.class, surface),
            ClassParameter.from(Bitmap.class, bitmap),
            ClassParameter.from(Rect.class, bounds));
      } catch (RuntimeException e) {
        // An invisible/relayouting window's Surface can transiently have a null ImageReader
        // right after a WindowInsetsController.hide/show transition; draw the view directly.
        root.view.draw(new Canvas(bitmap));
      }
    } else {
      root.view.draw(new Canvas(bitmap));
    }
  }

  /**
   * Dispatches [event] to the windows on display [id], as {@code ShadowUiAutomation} does for the
   * whole screen: a touch to the top-most touchable window under it (or a touch-modal one), a key
   * to the top-most focusable window.
   */
  public static boolean inject(InputEvent event, int id) {
    if (Looper.myLooper() != Looper.getMainLooper()) {
      // A copy, as a device's input system takes one: the caller may recycle its event as soon
      // as this returns (Compose's test input does), and a recycled MotionEvent has no samples
      // left, so delivering it threw IndexOutOfBoundsException on the main thread.
      InputEvent copy =
          event instanceof MotionEvent
              ? MotionEvent.obtain((MotionEvent) event)
              : event instanceof KeyEvent ? new KeyEvent((KeyEvent) event) : event;
      new Handler(Looper.getMainLooper()).post(() -> inject(copy, id));
      return true;
    }
    if (event instanceof KeyEvent && SimulatorHooks.wearInterceptsKey((KeyEvent) event, id)) {
      return true;
    }
    if (event instanceof MotionEvent && id == android.view.Display.DEFAULT_DISPLAY) {
      TouchMarks.record((MotionEvent) event);
    }
    List<Root> roots = roots(id, hidden());
    if (event instanceof KeyEvent) {
      KeyEvent key = (KeyEvent) event;
      boolean glasses = GlassesTouchpad.isGlassesDisplay(id);
      // The glasses' D-pad sends the D-pad keys there, and nobody touches that display.
      if (glasses) key = GlassesTouchpad.fromDpad(RuntimeEnvironment.getApplication(), key, id);
      for (Root root : roots) {
        if (root.focusable()) {
          dispatchKey(root, key, glasses);
          break;
        }
      }
      return true;
    }
    MotionEvent motion = (MotionEvent) event;
    if (!motion.isFromSource(InputDevice.SOURCE_CLASS_POINTER)) return toFocus(motion, roots);
    if (edgeBack != null && edgeBack.intercept(motion, id)) return true;
    return dispatchTouch(motion, id);
  }

  /**
   * Dispatches [key] to [root], matching {@code ViewRootImpl.ViewPostImeInputStage}: navigation
   * keys leave touch mode on any form factor, and an unhandled Tab or D-pad down moves focus
   * through {@link android.view.FocusFinder}.
   */
  private static void dispatchKey(Root root, KeyEvent key, boolean glasses) {
    int direction = focusDirection(key);
    boolean navKey = direction != 0 || isConfirmKey(key.getKeyCode());
    boolean leftTouchMode = false;
    View beforeFocus = root.view.findFocus();
    if ((glasses || (navKey && key.getAction() == KeyEvent.ACTION_DOWN))
        && root.view.isInTouchMode()) {
      leaveTouchMode(root);
      leftTouchMode = true;
    }
    View afterTouchModeFocus = root.view.findFocus();
    // Leaving touch mode on a plain view hierarchy already placed focus on the first focusable
    // view; do not advance past it on the same Tab/D-pad press. A Compose host (which manages
    // internal focus through its AccessibilityNodeProvider) still needs the key event.
    if (leftTouchMode
        && !glasses
        && direction != 0
        && beforeFocus == null
        && afterTouchModeFocus != null
        && afterTouchModeFocus.getAccessibilityNodeProvider() == null) {
      return;
    }
    boolean handled = root.view.dispatchKeyEvent(key);
    if (!handled && key.getAction() == KeyEvent.ACTION_DOWN && direction != 0) {
      moveViewFocus(root.view, direction);
    }
  }

  private static int focusDirection(KeyEvent key) {
    switch (key.getKeyCode()) {
      case KeyEvent.KEYCODE_TAB:
        return key.isShiftPressed() ? View.FOCUS_BACKWARD : View.FOCUS_FORWARD;
      case KeyEvent.KEYCODE_NAVIGATE_NEXT:
        return View.FOCUS_FORWARD;
      case KeyEvent.KEYCODE_NAVIGATE_PREVIOUS:
        return View.FOCUS_BACKWARD;
      case KeyEvent.KEYCODE_DPAD_UP:
        return View.FOCUS_UP;
      case KeyEvent.KEYCODE_DPAD_DOWN:
        return View.FOCUS_DOWN;
      case KeyEvent.KEYCODE_DPAD_LEFT:
        return View.FOCUS_LEFT;
      case KeyEvent.KEYCODE_DPAD_RIGHT:
        return View.FOCUS_RIGHT;
      default:
        return 0;
    }
  }

  private static boolean isConfirmKey(int keyCode) {
    return keyCode == KeyEvent.KEYCODE_DPAD_CENTER
        || keyCode == KeyEvent.KEYCODE_ENTER
        || keyCode == KeyEvent.KEYCODE_NUMPAD_ENTER
        || keyCode == KeyEvent.KEYCODE_SPACE;
  }

  /**
   * Moves view focus inside [rootView] in [direction], as {@code ViewRootImpl} does when {@code
   * dispatchKeyEvent} returns false.
   */
  static boolean moveViewFocus(View rootView, int direction) {
    if (!(rootView instanceof android.view.ViewGroup)) return false;
    android.view.ViewGroup root = (android.view.ViewGroup) rootView;
    View focused = root.findFocus();
    View next = null;
    if (focused != null) {
      next = focused.focusSearch(direction);
    }
    if (next == null) {
      next = android.view.FocusFinder.getInstance().findNextFocus(root, focused, direction);
    }
    if (next == null
        && focused != null
        && (direction == View.FOCUS_FORWARD || direction == View.FOCUS_BACKWARD)) {
      // Wrap around within the window for Tab / Shift+Tab, as ViewRootImpl does.
      next = android.view.FocusFinder.getInstance().findNextFocus(root, null, direction);
    }
    if (next != null && next != focused) {
      return next.requestFocus(direction);
    }
    return false;
  }

  /**
   * A motion with no position on the display (a glasses touchpad's {@code SOURCE_TOUCH_NAVIGATION}
   * stroke, a rotary encoder's turn) to the focused view of the display's focused window, as the
   * input dispatcher sends keys. A display nobody touches (the glasses') is not in touch mode, so
   * its window has a focused view: where none has focus yet, the window's default one takes it.
   */
  private static boolean toFocus(MotionEvent motion, List<Root> roots) {
    for (Root root : roots) {
      if (!root.focusable()) continue;
      if (root.view.isInTouchMode()) leaveTouchMode(root);
      return root.view.dispatchGenericMotionEvent(motion);
    }
    return false;
  }

  /**
   * Takes [root]'s window out of touch mode, as a window on a display with no touchscreen is: its
   * {@code ViewRootImpl} then gives the window's default view focus, as it does for a key.
   */
  static void leaveTouchMode(Root root) {
    try {
      ReflectionHelpers.callInstanceMethod(
          root.impl,
          "ensureTouchModeLocally",
          ReflectionHelpers.ClassParameter.from(boolean.class, false));
    } catch (RuntimeException e) {
      System.err.println("simulator: cannot leave touch mode: " + e);
    }
    if (root.view.findFocus() == null) root.view.restoreDefaultFocus();
  }

  /** Puts [root]'s window in touch mode, as a touch on its display does. */
  static void enterTouchMode(Root root) {
    try {
      ReflectionHelpers.callInstanceMethod(
          root.impl,
          "ensureTouchModeLocally",
          ReflectionHelpers.ClassParameter.from(boolean.class, true));
    } catch (RuntimeException e) {
      System.err.println("simulator: cannot enter touch mode: " + e);
    }
  }

  /** Gesture navigation's Back swipe, on a phone; null where the device has none. */
  static EdgeBackGesture edgeBack;

  /** [motion] to the windows on display [id], past any system gesture. */
  static boolean dispatchTouch(MotionEvent motion, int id) {
    if (SimulatorHooks.spatialDisplayActive(id) && SimulatorHooks.spatialInject(motion, id)) {
      if (motion.getActionMasked() == MotionEvent.ACTION_DOWN) {
        lastAppTouch = SystemClock.uptimeMillis();
      }
      return true;
    }
    List<Root> roots = roots(id, hidden());
    int action = motion.getActionMasked();
    // The rest of a gesture goes where its down went, wherever the pointer is now, as a device's
    // input dispatcher keeps it on the window that took the down.
    View captured = gestureTargets.get(id);
    if (captured != null && action != MotionEvent.ACTION_DOWN && !generic(motion)) {
      if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
        gestureTargets.remove(id);
      }
      for (Root root : roots) {
        if (root.view == captured) {
          deliver(root, motion);
          return true;
        }
      }
      // Its window went away mid-gesture: the rest goes where it falls.
    }
    List<Root> touchable = new ArrayList<>();
    for (Root root : roots) if (root.touchable()) touchable.add(root);
    for (int i = 0; i < touchable.size(); i++) {
      Root root = touchable.get(i);
      if (i == touchable.size() - 1 || root.touchModal() || root.inside(motion)) {
        if (action == MotionEvent.ACTION_DOWN) {
          gestureTargets.put(id, root.view);
          if (root.params.type < WindowManager.LayoutParams.FIRST_SYSTEM_WINDOW) {
            lastAppTouch = SystemClock.uptimeMillis();
          }
        }
        deliver(root, motion);
        break;
      } else if (motion.getActionMasked() == MotionEvent.ACTION_DOWN
          && !root.touchModal()
          && root.has(WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH)) {
        MotionEvent outside = MotionEvent.obtain(motion);
        outside.setAction(MotionEvent.ACTION_OUTSIDE);
        outside.offsetLocation(-root.location.x, -root.location.y);
        root.view.dispatchTouchEvent(outside);
        outside.recycle();
      }
    }
    return true;
  }

  /** When a touch last went down on one of the app's own windows, in uptime. */
  static volatile long lastAppTouch;

  /** The window each display's current gesture went to on its down. */
  private static final Map<Integer, View> gestureTargets = new HashMap<>();

  private static boolean generic(MotionEvent motion) {
    return motion.isFromSource(InputDevice.SOURCE_MOUSE)
        && (motion.getActionMasked() == MotionEvent.ACTION_SCROLL
            || motion.getActionMasked() == MotionEvent.ACTION_HOVER_MOVE);
  }

  /**
   * Dispatches a pointer scroll ({@code SOURCE_MOUSE}, {@code ACTION_SCROLL}) to the top-most
   * touchable window under its position on display [id], with window-local coordinates. Returns
   * whether the window handled it, or {@code null} when display [id] has no touchable window.
   */
  public static Boolean dispatchScroll(MotionEvent motion, int id) {
    if (SimulatorHooks.spatialDisplayActive(id)) {
      return SimulatorHooks.spatialInject(motion, id);
    }
    List<Root> roots = roots(id, hidden());
    List<Root> touchable = new ArrayList<>();
    for (Root root : roots) if (root.touchable()) touchable.add(root);
    for (int i = 0; i < touchable.size(); i++) {
      Root root = touchable.get(i);
      if (i == touchable.size() - 1 || root.touchModal() || root.inside(motion)) {
        return deliver(root, motion);
      }
    }
    return null;
  }

  private static boolean deliver(Root root, MotionEvent motion) {
    motion.offsetLocation(-root.location.x, -root.location.y);
    boolean handled =
        generic(motion)
            ? root.view.dispatchGenericMotionEvent(motion)
            : root.view.dispatchTouchEvent(motion);
    motion.offsetLocation(root.location.x, root.location.y);
    return handled;
  }

  /**
   * Where an event from Robolectric's own window goes: its mouse is over the default display, and
   * its keys follow whichever simulator window has focus.
   */
  public static int routeOf(InputEvent event) {
    return event instanceof KeyEvent ? focusedDisplay : Display.DEFAULT_DISPLAY;
  }

  /**
   * The display whose simulator window [component] is in: a secondary display's window, or
   * Robolectric's own (the default display's); null for any other window.
   */
  static Integer displayOf(java.awt.Component component) {
    for (java.awt.Component c = component; c != null; c = c.getParent()) {
      if (c instanceof Panel) return ((Panel) c).display;
    }
    JPanel main = SimulatorPanelRegistry.getActivePanel();
    Window owner = main == null ? null : SwingUtilities.getWindowAncestor(main);
    if (owner != null && component != null && SwingUtilities.getWindowAncestor(component) == owner) {
      return Display.DEFAULT_DISPLAY;
    }
    if (owner != null && component == owner) return Display.DEFAULT_DISPLAY;
    return null;
  }

  // ---------------------------------------------------------------------------------------------
  // A window per secondary display

  /**
   * Where the connected glasses' frames go for a desktop shell in another process ({@code
   * android-simulator --desktop}, whose simulator has no windows of its own): a {@link
   * FrameStream} file, as the default display's are. Null for none.
   */
  static final String GLASSES_FRAMES_PROPERTY = "composeai.simulator.glassesFrames";

  private FrameStream glassesFrames;
  private int[] lastGlassesPixels;

  /** One simulator cycle: repaints each secondary display's window, a few times a second. */
  void cycle() {
    String glassesPath = System.getProperty(GLASSES_FRAMES_PROPERTY);
    boolean streaming = glassesPath != null && ProjectedGlasses.displayId() >= 0;
    if (windows.isEmpty() && !streaming) return;
    long now = System.nanoTime() / 1_000_000;
    if (now - lastFrame < WINDOW_FRAME_MS) return;
    lastFrame = now;
    if (streaming) streamGlasses(glassesPath);
    for (Map.Entry<Integer, DisplayWindow> e : windows.entrySet()) {
      try {
        Bitmap bitmap = capture(e.getKey());
        if (bitmap == null) continue;
        int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
        bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
        int w = bitmap.getWidth();
        int h = bitmap.getHeight();
        bitmap.recycle();
        DisplayWindow window = e.getValue();
        SwingUtilities.invokeLater(() -> window.show(pixels, w, h));
      } catch (Exception ex) {
        // A display removed mid-frame: the next cycle no longer has it.
      }
    }
  }

  /** Writes the glasses' display to [path] when its picture changed since the last frame. */
  private void streamGlasses(String path) {
    int id = ProjectedGlasses.displayId();
    try {
      Bitmap bitmap = capture(id);
      if (bitmap == null) return;
      int[] pixels = new int[bitmap.getWidth() * bitmap.getHeight()];
      bitmap.getPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
      if (java.util.Arrays.equals(pixels, lastGlassesPixels)) {
        bitmap.recycle();
        return;
      }
      lastGlassesPixels = pixels;
      if (glassesFrames == null) {
        glassesFrames = new FrameStream();
        glassesFrames.start(
            java.nio.file.Path.of(path), bitmap.getWidth(), bitmap.getHeight(), null);
      }
      glassesFrames.recordFrame(bitmap);
      bitmap.recycle();
    } catch (Exception e) {
      // The glasses disconnected mid-frame: the next cycle no longer streams them.
    }
  }

  private void openWindow(int id) {
    openWindow(id, display(id).getName() + " — display " + id, () -> unplug(id));
  }

  /** Opens display [id]'s window, titled [title]; closing it runs [onClose]. */
  private void openWindow(int id, String title, Runnable onClose) {
    if (headless) return;
    Point size = new Point();
    display(id).getRealSize(size);
    DisplayWindow window = new DisplayWindow(id);
    windows.put(id, window);
    SwingUtilities.invokeLater(() -> window.open(title, size.x, size.y, onClose));
  }

  /** The person closed a display's window: the display goes, as if its cable were pulled. */
  private void unplug(int id) {
    new Handler(Looper.getMainLooper())
        .post(
            () -> {
              if (added.containsKey(id)) remove(id);
            });
  }

  private void closeWindow(int id) {
    DisplayWindow window = windows.remove(id);
    if (window != null) SwingUtilities.invokeLater(window::close);
  }

  private void resizeWindow(int id) {
    DisplayWindow window = windows.get(id);
    if (window == null) return;
    Point size = new Point();
    display(id).getRealSize(size);
    SwingUtilities.invokeLater(() -> window.resize(size.x, size.y));
  }

  /** A secondary display's Swing window: its picture, and mouse and keys into its windows. */
  private static final class DisplayWindow {
    /** Pixels between windows laid out side by side. */
    static final int GAP = 16;

    final int id;
    JFrame frame;
    Panel panel;

    DisplayWindow(int id) {
      this.id = id;
    }

    void open(String title, int width, int height, Runnable onClose) {
      panel = new Panel(id);
      panel.setPreferredSize(new Dimension(width, height));
      frame = new JFrame(title);
      frame.setDefaultCloseOperation(WindowConstants.DO_NOTHING_ON_CLOSE);
      frame.addWindowListener(
          new WindowAdapter() {
            @Override
            public void windowClosing(WindowEvent e) {
              onClose.run();
            }
          });
      frame.addWindowFocusListener(
          new WindowAdapter() {
            @Override
            public void windowGainedFocus(WindowEvent e) {
              focusedDisplay = id;
            }

            @Override
            public void windowLostFocus(WindowEvent e) {
              if (focusedDisplay == id) focusedDisplay = Display.DEFAULT_DISPLAY;
            }
          });
      frame.getContentPane().add(panel);
      frame.pack();
      WindowZoom zoom = WindowZoom.install(frame, panel, width, height);
      WindowZoom.main();
      JPanel main = SimulatorPanelRegistry.getActivePanel();
      Window owner = main == null ? null : SwingUtilities.getWindowAncestor(main);
      if (owner != null) {
        // In a row to the right of the phone, past every display window already open.
        int x = owner.getX() + owner.getWidth() + GAP;
        for (Window open : Window.getWindows()) {
          if (open != frame && open != owner && open.isShowing()) {
            x = Math.max(x, open.getX() + open.getWidth() + GAP);
          }
        }
        frame.setLocation(x, owner.getY());
        zoom.fitBeside(x);
      }
      frame.setVisible(true);
    }

    void show(int[] pixels, int width, int height) {
      if (panel != null) panel.show(pixels, width, height);
    }

    void resize(int width, int height) {
      if (panel == null) return;
      WindowZoom zoom = WindowZoom.of(panel);
      if (zoom != null) {
        zoom.deviceSize(width, height);
        return;
      }
      panel.setPreferredSize(new Dimension(width, height));
      frame.pack();
    }

    void close() {
      if (frame != null) frame.dispose();
    }
  }

  private static final class Panel extends JPanel {
    /** The shortest time between two touchpad strokes the wheel sends. */
    private static final long STROKE_MS = 150;

    private final int display;
    private long lastStroke;
    private BufferedImage image;
    private long downTime;
    private boolean pressed;

    Panel(int display) {
      this.display = display;
      setFocusable(true);
      setFocusTraversalKeysEnabled(false);
      // Robolectric's handler injects through UiAutomation, which routes keys to the focused
      // display's windows.
      addKeyListener(new KeyboardHandler());
      MouseAdapter mouse =
          new MouseAdapter() {
            @Override
            public void mousePressed(MouseEvent e) {
              if (!SwingUtilities.isLeftMouseButton(e)) return;
              requestFocusInWindow();
              focusedDisplay = display;
              pressed = true;
              downTime = SystemClock.uptimeMillis();
              post(e, MotionEvent.ACTION_DOWN);
            }

            @Override
            public void mouseDragged(MouseEvent e) {
              if (pressed) post(e, MotionEvent.ACTION_MOVE);
            }

            @Override
            public void mouseReleased(MouseEvent e) {
              if (!pressed) return;
              pressed = false;
              post(e, MotionEvent.ACTION_UP);
            }
          };
      addMouseListener(mouse);
      addMouseMotionListener(mouse);
      // The glasses have no wheel: on their display it strokes the touchpad, forward or back.
      addMouseWheelListener(
          e -> {
            if (!GlassesTouchpad.isGlassesDisplay(display) || e.getWheelRotation() == 0) return;
            e.consume();
            // One stroke per notch, at most one a stroke's length apart: a trackpad's flood of
            // small notches would otherwise queue strokes long after the hand has stopped.
            long now = System.nanoTime() / 1_000_000;
            if (now - lastStroke < STROKE_MS) return;
            lastStroke = now;
            String gesture = e.getWheelRotation() > 0 ? "swipe_forward" : "swipe_backward";
            new Handler(Looper.getMainLooper())
                .post(() -> SimulatorHooks.touchpad(display, gesture));
          });
    }

    private void post(MouseEvent e, int action) {
      MotionEvent event =
          MotionEvent.obtain(downTime, SystemClock.uptimeMillis(), action, e.getX(), e.getY(), 0);
      event.setSource(InputDevice.SOURCE_TOUCHSCREEN);
      inject(event, display);
      e.consume();
    }

    void show(int[] pixels, int width, int height) {
      if (image == null || image.getWidth() != width || image.getHeight() != height) {
        image = new BufferedImage(width, height, BufferedImage.TYPE_INT_ARGB);
      }
      int[] data = ((DataBufferInt) image.getRaster().getDataBuffer()).getData();
      System.arraycopy(pixels, 0, data, 0, Math.min(pixels.length, data.length));
      repaint();
    }

    @Override
    protected void paintComponent(Graphics g) {
      super.paintComponent(g);
      if (image != null) g.drawImage(image, 0, 0, this);
    }
  }
}
