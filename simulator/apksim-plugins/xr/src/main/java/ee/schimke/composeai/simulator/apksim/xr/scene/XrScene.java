package ee.schimke.composeai.simulator.apksim.xr.scene;

import android.app.Activity;
import android.content.pm.PackageManager;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.LinearGradient;
import android.graphics.Matrix;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.util.Size;
import android.view.SurfaceControlViewHost;
import android.view.View;
import android.view.WindowManager;
import com.android.extensions.xr.XrExtensionResult;
import com.android.extensions.xr.XrExtensions;
import com.android.extensions.xr.environment.EnvironmentVisibilityState;
import com.android.extensions.xr.environment.PassthroughVisibilityState;
import com.android.extensions.xr.function.Consumer;
import com.android.extensions.xr.node.InputEvent;
import com.android.extensions.xr.node.Mat4f;
import com.android.extensions.xr.node.Node;
import com.android.extensions.xr.node.NodeTransform;
import com.android.extensions.xr.node.Quatf;
import com.android.extensions.xr.node.ReformEvent;
import com.android.extensions.xr.node.ReformOptions;
import com.android.extensions.xr.node.Vec3;
import com.android.extensions.xr.space.Bounds;
import com.android.extensions.xr.space.HitTestResult;
import com.android.extensions.xr.space.PerceivedResolution;
import com.android.extensions.xr.space.SpatialCapabilities;
import com.android.extensions.xr.space.SpatialState;
import com.android.extensions.xr.space.VisibilityState;
import dev.apksim.plugin.PluginContext;
import dev.apksim.plugin.WindowScene;
import java.io.Closeable;
import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.function.IntConsumer;

/**
 * The space round the user of a headset: what the app's SceneCore builds through the system's
 * library ({@code com.android.extensions.xr}), which space each activity has, and how it looks on
 * the screen.
 *
 * <p>In Home Space the activity's window is one panel, shown as a tablet's screen is. In Full Space
 * the front activity has the room: its panels (its own window, and the views SceneCore gave a
 * SurfaceControlViewHost) are drawn in perspective, the far ones first, as a camera going round the
 * origin sees them, over a drawn room. A touch goes to the panel under it, at the place on the
 * panel. 3D models, environments and videos are not drawn.
 *
 * <p>The graph is under the class's lock; the drawing, placing and touching are the main thread's.
 */
public final class XrScene {
  /** In the options an activity is started with ({@link XrExtensions#setFullSpaceStartMode}). */
  public static final String START_FULL_SPACE = "apksim.xr.START_FULL_SPACE";

  private static final String START_PROPERTY = "android.window.PROPERTY_XR_ACTIVITY_START_MODE";
  private static final float FIELD_OF_VIEW = 56;
  private static final float NEAR = 0.08f;
  private static final float DISTANCE = 1.6f;
  private static final int FOCUS_MARGIN = 48;

  /** What an activity has. */
  private static final class Session {
    boolean full;
    Node scene;
    Node window;
    Node environment;
    float aspectRatio = -1;
    Executor stateExecutor;
    Consumer<SpatialState> onState;
    SpatialState told;
    Executor visibilityExecutor;
    Consumer<VisibilityState> onVisibility;
    VisibilityState shown;
  }

  /** A window on the screen: its panel's transform, and the window's place on that panel. */
  private static final class Placement implements WindowScene.Panel {
    final SceneNode node;
    final View root;
    final Matrix toScreen;
    final Matrix toPanel;
    final float distance;
    final float alpha;
    final float corner;

    Placement(
        SceneNode node,
        View root,
        Matrix toScreen,
        Matrix toPanel,
        float distance,
        float alpha,
        float corner) {
      this.node = node;
      this.root = root;
      this.toScreen = toScreen;
      this.toPanel = toPanel;
      this.distance = distance;
      this.alpha = alpha;
      this.corner = corner;
    }

    @Override
    public View root() {
      return root;
    }

    @Override
    public float[] toPanel(float x, float y) {
      float[] at = {x, y};
      toPanel.mapPoints(at);
      return at;
    }

    @Override
    public void toScreen(Rect r) {
      RectF f = new RectF(r);
      toScreen.mapRect(f);
      r.set(Math.round(f.left), Math.round(f.top), Math.round(f.right), Math.round(f.bottom));
    }

    @Override
    public void enter(Canvas c, View window) {
      c.concat(toScreen);
      RectF whole = new RectF(0, 0, root.getWidth(), root.getHeight());
      if (alpha < 1) c.saveLayerAlpha(whole, Math.round(alpha * 255));
      if (window != root || !(corner > 0)) return;
      Path round = new Path();
      round.addRoundRect(whole, corner, corner, Path.Direction.CW);
      c.clipPath(round);
    }
  }

  private record Subscription(
      SceneNode node, Executor executor, Consumer<NodeTransform> callback) {}

  private static final Map<Activity, Session> sessions = new WeakHashMap<>();
  private static final Map<Subscription, NodeTransform> subscriptions = new IdentityHashMap<>();
  private static volatile Activity front;

  /** The class of an activity that is being started in Full Space ({@link #START_FULL_SPACE}). */
  private static volatile String startingFull;

  /** Counts what changes the picture. */
  private static volatile int revision;

  private static final Handler main = new Handler(Looper.getMainLooper());

  private static float yaw;
  private static float pitch;
  private static float distance = DISTANCE;
  private static String focus = "";
  private static boolean guides = true;

  /** Of a user who has not been asked by an app: the room is seen. */
  private static float roomOpacity = 1;

  private static SceneNode captured;
  private static Executor captureExecutor;
  private static Consumer<Integer> onCapture;

  static PluginContext context;

  /** What apksim asks of the room, on the main thread. */
  public static final WindowScene WINDOWS =
      new WindowScene() {
        @Override
        public boolean active() {
          return spatial();
        }

        @Override
        public boolean changed() {
          return drawn != revision && (spatial() || drawnSpatial);
        }

        @Override
        public List<View> windows(List<View> windows) {
          front(context.frontActivity());
          return withPanels(windows);
        }

        @Override
        public Panel panel(View window) {
          return placement(window);
        }

        @Override
        public boolean drawBackground(Canvas canvas, int width, int height) {
          return drawRoom(canvas, width, height);
        }

        @Override
        public void pointer(int action, float x, float y, Panel on) {
          XrScene.pointer(action, x, y, (Placement) on);
        }

        @Override
        public void starting(String activity, Bundle options) {
          startingFull = options.getBoolean(START_FULL_SPACE) ? activity : null;
        }
      };

  private XrScene() {}

  public static void install(PluginContext of) {
    context = of;
  }

  // ---------------------------------------------------------------- the library's side

  public static void edit(Runnable change) {
    List<Runnable> told;
    synchronized (XrScene.class) {
      change.run();
      told = tellTransforms();
    }
    told.forEach(Runnable::run);
    changed();
    Activity a = front;
    if (a != null) tellState(a); // its passthrough is a node's
  }

  static void changed() {
    revision++;
    main.post(() -> {}); // the loop, which may sleep, asks whether it changed
  }

  private static synchronized Session session(Activity activity) {
    return sessions.computeIfAbsent(
        activity,
        a -> {
          Session s = new Session();
          boolean asked = a.getClass().getName().equals(startingFull);
          if (asked) startingFull = null;
          s.full = asked || startsInFullSpace(a);
          return s;
        });
  }

  private static boolean startsInFullSpace(Activity a) {
    PackageManager pm = a.getPackageManager();
    for (int i = 0; i < 2; i++) { // the activity's own, else the application's
      try {
        PackageManager.Property p =
            i == 0
                ? pm.getProperty(START_PROPERTY, a.getComponentName())
                : pm.getProperty(START_PROPERTY, a.getPackageName());
        String mode = p.getString();
        return mode != null && mode.startsWith("XR_ACTIVITY_START_MODE_FULL_SPACE");
      } catch (PackageManager.NameNotFoundException e) {
        // not declared there
      }
    }
    return false;
  }

  public static int attach(Activity activity, Node scene, Node window) {
    Session s = session(activity);
    synchronized (XrScene.class) {
      s.scene = scene;
      s.window = window;
      if (window != null) window.state.setParent(scene.state);
    }
    changed();
    tellState(activity);
    return XrExtensionResult.XR_RESULT_SUCCESS;
  }

  public static int environment(Activity activity, Node environment) {
    Session s = session(activity);
    synchronized (XrScene.class) {
      s.environment = environment;
    }
    changed();
    tellState(activity);
    return XrExtensionResult.XR_RESULT_SUCCESS;
  }

  public static int preferAspectRatio(Activity activity, float ratio) {
    session(activity).aspectRatio = ratio;
    tellState(activity);
    return XrExtensionResult.XR_RESULT_SUCCESS;
  }

  public static int fullSpace(Activity activity, boolean enter) {
    Session s = session(activity);
    if (s.full == enter) return XrExtensionResult.XR_RESULT_IGNORED_ALREADY_APPLIED;
    if (enter && activity != front)
      front(context.frontActivity()); // just started, and asked in its onCreate
    if (enter && activity != front) return XrExtensionResult.XR_RESULT_ERROR_NOT_ALLOWED;
    s.full = enter;
    changed();
    tellState(activity);
    return XrExtensionResult.XR_RESULT_SUCCESS;
  }

  /** The activity's window takes that size, in pixels, as a panel that the user resized does. */
  public static void resizeWindow(Activity activity, int width, int height, IntConsumer result) {
    onMain(
        () -> {
          try {
            activity.getWindow().setLayout(width, height);
            result.accept(XrExtensionResult.XR_RESULT_SUCCESS);
          } catch (RuntimeException e) {
            System.err.println(
                "[apksim] xr: the main panel cannot be "
                    + width
                    + "x"
                    + height
                    + " px: "
                    + e.getMessage());
            result.accept(XrExtensionResult.XR_RESULT_ERROR_SYSTEM);
          }
          tellState(activity);
        });
  }

  public static SpatialState state(Activity activity) {
    Session s = session(activity);
    View decor = decor(activity);
    int w = decor == null ? 0 : decor.getWidth(), h = decor == null ? 0 : decor.getHeight();
    if (w == 0 || h == 0) {
      Rect r = activity.getWindowManager().getCurrentWindowMetrics().getBounds();
      w = r.width();
      h = r.height();
    }
    float ppm = pixelsPerMetre(activity);
    synchronized (XrScene.class) {
      float asked = s.scene == null ? Float.NaN : s.scene.state.askedPassthrough();
      if (s.environment != null && !Float.isNaN(s.environment.state.passthrough))
        asked = s.environment.state.passthrough;
      boolean app = s.full && !Float.isNaN(asked);
      float opacity = app ? asked : s.full && s.environment != null ? 0 : roomOpacity;
      int seen =
          opacity <= 0
              ? PassthroughVisibilityState.DISABLED
              : app ? PassthroughVisibilityState.APP : PassthroughVisibilityState.HOME;
      int around =
          opacity >= 1
              ? EnvironmentVisibilityState.INVISIBLE
              : s.full && s.environment != null
                  ? EnvironmentVisibilityState.APP_VISIBLE
                  : EnvironmentVisibilityState.HOME_VISIBLE;
      Bounds bounds =
          s.full
              ? new Bounds(
                  Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY, Float.POSITIVE_INFINITY)
              : new Bounds(w / ppm, h / ppm, 0);
      return new SpatialState(
          bounds,
          new SpatialCapabilities(s.full),
          new EnvironmentVisibilityState(around),
          new PassthroughVisibilityState(seen, opacity),
          s.scene,
          s.window,
          s.environment,
          new Size(w, h),
          s.aspectRatio);
    }
  }

  public static void onState(
      Activity activity, Executor executor, Consumer<SpatialState> callback) {
    Session s = session(activity);
    SpatialState now = callback == null ? null : state(activity);
    synchronized (XrScene.class) {
      s.stateExecutor = executor;
      s.onState = callback;
      s.told = now;
    }
  }

  /** Tells the activity's app its state if it is another than it last heard. */
  private static void tellState(Activity activity) {
    Session s = session(activity);
    SpatialState now = state(activity);
    Executor executor;
    Consumer<SpatialState> callback;
    synchronized (XrScene.class) {
      if (s.onState == null || now.equals(s.told)) return;
      s.told = now;
      executor = s.stateExecutor;
      callback = s.onState;
    }
    executor.execute(() -> callback.accept(now));
  }

  public static void onVisibility(
      Activity activity, Executor executor, Consumer<VisibilityState> callback) {
    Session s = session(activity);
    synchronized (XrScene.class) {
      s.visibilityExecutor = executor;
      s.onVisibility = callback;
      s.shown = null;
    }
    if (callback != null) tellVisibility(activity);
  }

  private static void tellVisibility(Activity activity) {
    Session s = session(activity);
    if (s.onVisibility == null) return;
    Size size = state(activity).getMainWindowSize();
    VisibilityState now =
        new VisibilityState(
            activity == front ? VisibilityState.FULLY_VISIBLE : VisibilityState.NOT_VISIBLE,
            new PerceivedResolution(size.getWidth(), size.getHeight()));
    Executor executor;
    Consumer<VisibilityState> callback;
    synchronized (XrScene.class) {
      if (s.onVisibility == null || now.equals(s.shown)) return;
      s.shown = now;
      executor = s.visibilityExecutor;
      callback = s.onVisibility;
    }
    executor.execute(() -> callback.accept(now));
  }

  public static Closeable subscribe(
      SceneNode node, Executor executor, Consumer<NodeTransform> callback) {
    Subscription s = new Subscription(node, executor, callback);
    List<Runnable> told;
    synchronized (XrScene.class) {
      subscriptions.put(s, null);
      told = tellTransforms();
    }
    told.forEach(Runnable::run);
    return () -> {
      synchronized (XrScene.class) {
        subscriptions.remove(s);
      }
    };
  }

  /**
   * Under the lock: each subscriber hears of a node that is elsewhere than it last heard, once what
   * is returned is run, without the lock: an executor may call the subscriber at once, and that may
   * end its subscription.
   */
  private static List<Runnable> tellTransforms() {
    List<Runnable> told = new ArrayList<>();
    for (Map.Entry<Subscription, NodeTransform> e : subscriptions.entrySet()) {
      Subscription s = e.getKey();
      NodeTransform last = e.getValue();
      Mat4f at = new Mat4f(s.node.world());
      boolean attached = s.node.parent != null, renderable = !Boolean.FALSE.equals(s.node.visible);
      if (last != null
          && last.getTransform().equals(at)
          && last.isAttached() == attached
          && last.isRenderable() == renderable) continue;
      NodeTransform now = new NodeTransform(at, SystemClock.uptimeNanos(), renderable, attached);
      e.setValue(now);
      told.add(() -> s.executor.execute(() -> s.callback.accept(now)));
    }
    return told;
  }

  public static void capture(SceneNode node, Executor executor, Consumer<Integer> callback) {
    synchronized (XrScene.class) {
      captured = node;
      captureExecutor = executor;
      onCapture = callback;
    }
    tellCapture(Node.POINTER_CAPTURE_STATE_ACTIVE, executor, callback);
  }

  /** Whether the pointer is a node's now: not while its scene's activity is behind another. */
  private static synchronized boolean capturing() {
    if (captured == null) return false;
    for (Map.Entry<Activity, Session> e : sessions.entrySet()) {
      Node scene = e.getValue().scene;
      if (scene != null && captured.under(scene.state)) return e.getKey() == front;
    }
    return true;
  }

  private static void tellCapture(int state, Executor executor, Consumer<Integer> callback) {
    executor.execute(() -> callback.accept(state));
  }

  public static void stopCapture(SceneNode node) {
    Executor executor;
    Consumer<Integer> callback;
    synchronized (XrScene.class) {
      if (captured != node) return;
      captured = null;
      executor = captureExecutor;
      callback = onCapture;
    }
    tellCapture(Node.POINTER_CAPTURE_STATE_STOPPED, executor, callback);
  }

  public static List<Node> contentNodes() {
    List<Node> out = new ArrayList<>();
    Session s = frontSession();
    synchronized (XrScene.class) {
      if (s != null && s.scene != null) collect(s.scene.state, n -> n.content != null, out);
    }
    return out;
  }

  private static void collect(
      SceneNode n, java.util.function.Predicate<SceneNode> which, List<Node> out) {
    if (which.test(n)) out.add(n.node);
    for (SceneNode c : n.children) collect(c, which, out);
  }

  /** Something the app asked for that this headset does not do: said once. */
  public static void gap(String what) {
    System.err.println("[apksim] xr: " + what);
  }

  /**
   * The view host behind a package: in this process, so the package's own remote interface is it.
   */
  public static Object content(SurfaceControlViewHost.SurfacePackage surfacePackage) {
    if (surfacePackage == null) return null;
    try {
      Object remote =
          surfacePackage.getClass().getMethod("getRemoteInterface").invoke(surfacePackage);
      if (remote == null) return null;
      Field host = remote.getClass().getDeclaredField("this$0");
      host.setAccessible(true);
      return host.get(remote);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  static View view(Object content) {
    return content instanceof SurfaceControlViewHost host ? host.getView() : null;
  }

  // ---------------------------------------------------------------- on the screen (main thread)

  /** The activity in front, or null. */
  private static void front(Activity activity) {
    Activity was = front;
    if (was == activity) return;
    boolean had = capturing();
    front = activity;
    forget();
    if (captured != null && capturing() != had)
      tellCapture(
          had ? Node.POINTER_CAPTURE_STATE_PAUSED : Node.POINTER_CAPTURE_STATE_ACTIVE,
          captureExecutor,
          onCapture);
    changed();
    if (was != null && sessions.containsKey(was)) tellVisibility(was);
    if (activity != null) tellVisibility(activity);
  }

  /** What destroyed activities had: their callbacks refer to them. */
  private static synchronized void forget() {
    for (java.util.Iterator<Map.Entry<Activity, Session>> it = sessions.entrySet().iterator();
        it.hasNext(); ) {
      Map.Entry<Activity, Session> e = it.next();
      if (!e.getKey().isDestroyed()) continue;
      Node scene = e.getValue().scene;
      it.remove();
      if (scene == null) continue;
      subscriptions.keySet().removeIf(s -> s.node.under(scene.state));
      if (captured != null && captured.under(scene.state)) stopCapture(captured);
    }
  }

  /** Between tests. */
  public static synchronized void clear() {
    sessions.clear();
    subscriptions.clear();
    captured = null;
    captureExecutor = null;
    onCapture = null;
    front = null;
    panels = List.of();
    laidOutAt = -1;
    base = null;
    yaw = 0;
    pitch = 0;
    distance = DISTANCE;
    focus = "";
    guides = true;
    roomOpacity = 1;
    Perception.clear();
  }

  private static Session frontSession() {
    Activity a = front;
    return a == null ? null : session(a);
  }

  private static View decor(Activity a) {
    return a == null || a.getWindow() == null ? null : a.getWindow().peekDecorView();
  }

  /** Whether the activity in front is in Full Space, with a scene. */
  public static boolean spatial() {
    Session s = front == null ? null : frontSession();
    return s != null && s.full && s.scene != null;
  }

  /** For the app as a whole ({@link #pixelsPerMetre(android.content.Context)}). */
  public static float pixelsPerMetre() {
    return pixelsPerMetre(context.application());
  }

  /** How large a panel is: one of 1000 dp is a metre wide. */
  public static float pixelsPerMetre(android.content.Context a) {
    return 1000f * a.getResources().getDisplayMetrics().density;
  }

  private static int laidOutAt = -1;
  private static int width = 2048;
  private static int height = 1280;
  private static List<int[]> laidOutSizes = List.of();
  private static List<Placement> panels = List.of();

  /**
   * Where the activity's own window is, or would be when the app hides that panel: its dialogs are
   * there.
   */
  private static Placement base;

  /** The picture's size changed, or is first known. */
  public static void size(int w, int h) {
    if (w == width && h == height) return;
    width = w;
    height = h;
    changed();
  }

  /** The front activity's panels, the far ones first; empty in Home Space. */
  private static List<Placement> panels() {
    if (!spatial()) return List.of();
    Session s = frontSession();
    synchronized (XrScene.class) {
      List<Node> shown = withContent(s);
      List<int[]> sizes = new ArrayList<>();
      List<View> views = new ArrayList<>();
      for (Node n : shown) {
        View v = viewOf(s, n);
        views.add(v);
        sizes.add(v == null ? null : new int[] {v.getWidth(), v.getHeight(), v.getVisibility()});
      }
      if (laidOutAt == revision && Arrays.deepEquals(sizes.toArray(), laidOutSizes.toArray()))
        return panels;
      Camera camera = new Camera();
      List<Placement> out = new ArrayList<>();
      SceneNode focused = focused(shown);
      for (int i = 0; i < shown.size(); i++) {
        SceneNode n = shown.get(i).state;
        View v = views.get(i);
        if (!isPanel(s, n, v)) continue;
        if (focused != null && n != focused) continue;
        Placement p = place(n, v, camera, focused != null);
        if (p != null) out.add(p);
      }
      out.sort((a, b) -> Float.compare(b.distance, a.distance));
      View main = decor(front);
      base = null;
      for (Placement p : out) if (p.root == main) base = p;
      if (base == null
          && focused == null
          && main != null
          && main.getWidth() > 0
          && main.getHeight() > 0) {
        base = place(s.window.state, main, camera, false);
      }
      laidOutAt = revision;
      laidOutSizes = sizes;
      return panels = out;
    }
  }

  private static List<Node> withContent(Session s) {
    List<Node> out = new ArrayList<>();
    collect(s.scene.state, n -> n == s.window.state || n.content != null, out);
    return out;
  }

  private static View viewOf(Session s, Node n) {
    return n == s.window ? decor(front) : n.state.view();
  }

  /** Whether the node is a panel in the scene, wherever the camera looks. */
  private static boolean isPanel(Session s, SceneNode n, View v) {
    return v != null && v.getWidth() > 0 && v.getHeight() > 0 && n.shownIn(s.scene.state);
  }

  private static SceneNode focused(List<Node> shown) {
    if (focus.isEmpty()) return null;
    for (Node n : shown) {
      if (focus.equalsIgnoreCase(label(n.state))) return n.state;
    }
    return null;
  }

  static String label(SceneNode n) {
    Session s = frontSession();
    if (s != null && s.window != null && n == s.window.state) return "main";
    return n.name == null || n.name.isEmpty()
        ? "panel-" + Integer.toHexString(System.identityHashCode(n))
        : n.name;
  }

  private static float[] sizeInMetres(SceneNode n, View v) {
    float ppm = n.pixelsPerMetre > 0 ? n.pixelsPerMetre : pixelsPerMetre(front);
    return new float[] {v.getWidth() / ppm, v.getHeight() / ppm};
  }

  private static Placement place(SceneNode n, View v, Camera camera, boolean alone) {
    float w = v.getWidth(), h = v.getHeight();
    float[] world = n.world();
    float[] metres = sizeInMetres(n, v);
    float[] onScreen = new float[8];
    float away = 1;
    if (alone) {
      float scale = Math.min((width - 2f * FOCUS_MARGIN) / w, (height - 2f * FOCUS_MARGIN) / h);
      float x = (width - w * scale) / 2, y = (height - h * scale) / 2;
      onScreen =
          new float[] {x, y, x + w * scale, y, x + w * scale, y + h * scale, x, y + h * scale};
    } else {
      float[] corners = {-1, 1, 1, 1, 1, -1, -1, -1};
      for (int i = 0; i < 4; i++) {
        float[] p =
            camera.project(
                XrMath.point(
                    world, corners[2 * i] * metres[0] / 2, corners[2 * i + 1] * metres[1] / 2, 0));
        if (p == null) return null; // behind the eye, or partly
        onScreen[2 * i] = p[0];
        onScreen[2 * i + 1] = p[1];
      }
      away = XrMath.length(XrMath.minus(XrMath.origin(world), camera.eye));
    }
    Matrix toScreen = new Matrix(), toPanel = new Matrix();
    if (!toScreen.setPolyToPoly(new float[] {0, 0, w, 0, w, h, 0, h}, 0, onScreen, 0, 4))
      return null;
    if (!toScreen.invert(toPanel)) return null; // seen from its edge
    return new Placement(
        n, v, toScreen, toPanel, away, n.worldAlpha(), n.cornerRadius / metres[0] * w);
  }

  /**
   * The windows, with the panels of the front activity's scene: those it embeds views in are not
   * the window manager's. Its own window goes among them by its distance, or out when the app has
   * hidden it.
   */
  private static List<View> withPanels(List<View> windows) {
    if (!spatial()) return windows;
    View main = decor(front);
    List<View> out = new ArrayList<>(windows.size() + 4);
    boolean placed = false;
    for (View w : windows) {
      if (w != main) {
        out.add(w);
        continue;
      }
      placed = true;
      for (Placement p : panels()) out.add(p.root);
    }
    if (!placed) return windows;
    return out;
  }

  /**
   * The panel a window is on: its own, or that of the window it belongs to (a dialog's, a popup's);
   * null when it is on none.
   */
  private static Placement placement(View root) {
    if (!spatial()) return null;
    List<Placement> all = panels();
    for (Placement p : all) {
      if (p.root == root) return p;
    }
    if (root.getLayoutParams() instanceof WindowManager.LayoutParams lp && lp.token != null) {
      for (Placement p : all) {
        if (p != base && lp.token == p.root.getWindowToken()) return p;
      }
    }
    return base;
  }

  private static int drawn = -1;

  private static boolean drawnSpatial;

  /** Draws the room, in Full Space; false in Home Space, where windows are drawn as on a tablet. */
  private static boolean drawRoom(Canvas c, int w, int h) {
    size(w, h);
    drawn = revision;
    drawnSpatial = spatial();
    if (!drawnSpatial) return false;
    float room = state(front).getPassthroughVisibility().getOpacity();
    Paint sky = new Paint();
    sky.setShader(
        new LinearGradient(
            0,
            0,
            0,
            h,
            new int[] {
              mix(0xff080b12, 0xff161e2c, room),
              mix(0xff0a0e18, 0xff1e2634, room),
              mix(0xff06090f, 0xff121620, room)
            },
            new float[] {0, 0.52f, 1},
            Shader.TileMode.CLAMP));
    c.drawRect(0, 0, w, h, sky);
    if (!guides || !focus.isEmpty()) return true;
    Camera camera = new Camera();
    Paint floor = new Paint(Paint.ANTI_ALIAS_FLAG);
    floor.setStrokeWidth(Math.max(1, w * 0.0007f));
    floor.setColor(Color.argb(Math.round(28 + 30 * room), 148, 163, 184));
    for (int i = -6; i <= 6; i++)
      camera.line(
          c, new float[] {i / 2f, Room.FLOOR, -3.5f}, new float[] {i / 2f, Room.FLOOR, 2}, floor);
    for (int i = -7; i <= 4; i++)
      camera.line(
          c, new float[] {-3, Room.FLOOR, i / 2f}, new float[] {3, Room.FLOOR, i / 2f}, floor);
    Paint edge = new Paint(Paint.ANTI_ALIAS_FLAG);
    edge.setStrokeWidth(Math.max(1.2f, w * 0.0009f));
    edge.setColor(Color.argb(Math.round(26 + 26 * room), 96, 165, 250));
    for (Room.Surface s : Room.SURFACES) {
      if (s == Room.SURFACES.get(0)) continue; // the floor, drawn as a grid
      float[][] at = s.corners();
      for (int i = 0; i < 4; i++) camera.line(c, at[i], at[(i + 1) % 4], edge);
    }
    return true;
  }

  private static int mix(int a, int b, float t) {
    return Color.rgb(
        Math.round(Color.red(a) + (Color.red(b) - Color.red(a)) * t),
        Math.round(Color.green(a) + (Color.green(b) - Color.green(a)) * t),
        Math.round(Color.blue(a) + (Color.blue(b) - Color.blue(a)) * t));
  }

  /** The eye, going round what it looks at. */
  private static final class Camera {
    final float[] eye;
    final float[] ahead;
    final float[] right;
    final float[] up;
    final float focal = height / 2f / (float) Math.tan(Math.toRadians(FIELD_OF_VIEW / 2));

    Camera() {
      double y = Math.toRadians(yaw), p = Math.toRadians(pitch);
      eye =
          new float[] {
            (float) (distance * Math.cos(p) * Math.sin(y)),
            (float) (-distance * Math.sin(p)),
            (float) (distance * Math.cos(p) * Math.cos(y))
          };
      ahead = XrMath.unit(XrMath.minus(new float[3], eye));
      right = XrMath.unit(XrMath.cross(ahead, new float[] {0, 1, 0}));
      up = XrMath.cross(right, ahead);
    }

    float depth(float[] world) {
      return XrMath.dot(XrMath.minus(world, eye), ahead);
    }

    /** Null behind the eye. */
    float[] project(float[] world) {
      float d = depth(world);
      if (d <= NEAR) return null;
      float[] from = XrMath.minus(world, eye);
      return new float[] {
        width / 2f + XrMath.dot(from, right) / d * focal,
        height / 2f - XrMath.dot(from, up) / d * focal
      };
    }

    float[] ray(float x, float y) {
      float[] d =
          XrMath.along(
              XrMath.along(ahead, right, (x - width / 2f) / focal), up, (height / 2f - y) / focal);
      return XrMath.unit(d);
    }

    void line(Canvas c, float[] a, float[] b, Paint paint) {
      float da = depth(a) - NEAR * 1.5f, db = depth(b) - NEAR * 1.5f;
      if (da <= 0 && db <= 0) return;
      if (da <= 0) a = XrMath.along(a, XrMath.minus(b, a), -da / (db - da));
      if (db <= 0) b = XrMath.along(b, XrMath.minus(a, b), -db / (da - db));
      float[] p = project(a), q = project(b);
      if (p != null && q != null) c.drawLine(p[0], p[1], q[0], q[1], paint);
    }
  }

  // ---------------------------------------------------------------- the user's hands

  /**
   * The pointer at (x, y) on the screen, also to the nodes that listen; {@code on} is the panel
   * under it, if any.
   */
  private static void pointer(int action, float x, float y, Placement on) {
    if (!spatial()) return;
    synchronized (XrScene.class) {
      SceneNode met = on == null ? null : on.node;
      boolean capturing = capturing();
      SceneNode hears = capturing ? captured : null;
      for (SceneNode n = met; hears == null && n != null; n = n.parent) {
        if (n.inputListener != null) hears = n;
      }
      if (hears == null || hears.inputListener == null) return;
      Camera camera = new Camera();
      float[] direction = camera.ray(x, y);
      InputEvent.HitInfo hit = null;
      if (met != null) {
        float[] at = on.toPanel(x, y);
        float[] metres = sizeInMetres(met, on.root), world = met.world();
        float[] place =
            XrMath.point(
                world,
                (at[0] / on.root.getWidth() - 0.5f) * metres[0],
                (0.5f - at[1] / on.root.getHeight()) * metres[1],
                0);
        direction = XrMath.unit(XrMath.minus(place, camera.eye));
        hit = new InputEvent.HitInfo(0, met.node, new Mat4f(inverse(world)), vec(place));
      }
      InputEvent e =
          new InputEvent(
              action,
              SystemClock.uptimeMillis(),
              vec(camera.eye),
              vec(direction),
              hit,
              capturing
                  ? InputEvent.DISPATCH_FLAG_CAPTURED_POINTER
                  : InputEvent.DISPATCH_FLAG_NONE);
      Consumer<InputEvent> listener = hears.inputListener;
      hears.inputExecutor.execute(() -> listener.accept(e));
    }
  }

  private static float[] inverse(float[] m) {
    float[] q = XrMath.rotationOf(m);
    float[] x = XrMath.column(m, 0), y = XrMath.column(m, 1), z = XrMath.column(m, 2);
    float[] turn =
        XrMath.compose(
            new float[3], new float[] {-q[0], -q[1], -q[2], q[3]}, new float[] {1, 1, 1});
    float[] shrink =
        XrMath.compose(
            new float[3],
            new float[] {0, 0, 0, 1},
            new float[] {1 / XrMath.length(x), 1 / XrMath.length(y), 1 / XrMath.length(z)});
    float[] back = XrMath.multiply(shrink, turn);
    float[] at = XrMath.point(back, -m[12], -m[13], -m[14]);
    back[12] = at[0];
    back[13] = at[1];
    back[14] = at[2];
    return back;
  }

  static Vec3 vec(float[] v) {
    return new Vec3(v[0], v[1], v[2]);
  }

  /** What the ray meets first: a panel of the activity's scene, also one the camera does not show. */
  public static HitTestResult hitTest(Activity activity, Vec3 origin, Vec3 direction, int filter) {
    float[] from = {origin.x, origin.y, origin.z},
        to = XrMath.unit(new float[] {direction.x, direction.y, direction.z});
    float best = Float.POSITIVE_INFINITY;
    float[] normal = null;
    if (activity == front && spatial() && (filter & XrExtensions.HIT_TEST_FILTER_INCLUDE_INSIDE_ACTIVITY) != 0) {
      synchronized (XrScene.class) {
        Session s = frontSession();
        for (Node n : withContent(s)) {
          View v = viewOf(s, n);
          if (!isPanel(s, n.state, v)) continue;
          float[] world = n.state.world(), metres = sizeInMetres(n.state, v);
          float t = XrMath.meets(from, to, world, 2);
          if (Float.isNaN(t) || t >= best) continue;
          float[] at = XrMath.inside(world, XrMath.along(from, to, t));
          if (Math.abs(at[0]) > metres[0] / 2 || Math.abs(at[1]) > metres[1] / 2) continue;
          best = t;
          normal = XrMath.unit(XrMath.column(world, 2));
        }
      }
    }
    if (normal == null)
      return new HitTestResult.Builder(best, null, false, HitTestResult.SURFACE_UNKNOWN).build();
    return new HitTestResult.Builder(
            best, vec(XrMath.along(from, to, best)), false, HitTestResult.SURFACE_PANEL)
        .setSurfaceNormal(vec(normal))
        .build();
  }

  /**
   * The user drags a movable panel to (x, y, z) of its parent, or a resizable one to w x h metres,
   * by the system's handles.
   */
  private static String reform(String name, boolean move, float[] to) {
    SceneNode n = null;
    ReformOptions options;
    float[] was, ray, eye;
    synchronized (XrScene.class) {
      for (Placement p : panels()) {
        if (name.equalsIgnoreCase(label(p.node))) n = p.node;
      }
      if (n == null) return "error: no panel " + name + ": " + names();
      options = n.reform;
      int needs = move ? ReformOptions.ALLOW_MOVE : ReformOptions.ALLOW_RESIZE;
      if (options == null || (options.getEnabledReform() & needs) == 0) {
        return "error: the app has not made " + label(n) + (move ? " movable" : " resizable");
      }
      was = n.position.clone();
      Camera c = new Camera();
      eye = c.eye;
      ray = c.ahead;
    }
    if (!move) {
      Vec3 min = options.getMinimumSize(), max = options.getMaximumSize();
      float ratio = options.getFixedAspectRatio(), least = min.x, most = max.x;
      if (ratio > 0) {  // the widths whose height is within its limits too
        least = Math.max(least, min.y * ratio);
        most = Math.min(most, max.y * ratio);
      }
      float width = Math.max(least, Math.min(most, to[0]));
      float height = ratio > 0 ? width / ratio : Math.max(min.y, Math.min(max.y, to[1]));
      to = new float[] {width, height, 0};
    }
    Vec3 size = move ? options.getCurrentSize() : vec(to);
    float[][] steps =
        move
            ? new float[][] {was, XrMath.along(was, XrMath.minus(to, was), 0.5f), to}
            : new float[][] {was, was, was};
    SceneNode node = n;
    for (int i = 0; i < 3; i++) {
      ReformEvent e =
          new ReformEvent(
              move ? ReformEvent.REFORM_TYPE_MOVE : ReformEvent.REFORM_TYPE_RESIZE,
              ReformEvent.REFORM_STATE_START + i,
              0,
              vec(eye),
              vec(ray),
              vec(eye),
              vec(ray),
              vec(steps[i]),
              new Quatf(n.orientation[0], n.orientation[1], n.orientation[2], n.orientation[3]),
              vec(n.scale),
              i == 0 ? options.getCurrentSize() : size);
      float[] at = steps[i];
      if (move && (options.getFlags() & ReformOptions.FLAG_ALLOW_SYSTEM_MOVEMENT) != 0)
        edit(() -> node.position = at);
      Consumer<ReformEvent> callback = options.getEventCallback();
      options.getEventExecutor().execute(() -> callback.accept(e));
    }
    return label(n)
        + (move
            ? " moved to " + numbers(to)
            : " resized to " + numbers(new float[] {to[0], to[1]}));
  }

  private static void onMain(Runnable r) {
    if (Looper.getMainLooper().isCurrentThread()) r.run();
    else new Handler(Looper.getMainLooper()).post(r);
  }

  // ---------------------------------------------------------------- the `xr` command

  private static final String USAGE =
      "error: xr [info|space home|full|view [YAW] [PITCH] [DISTANCE]|focus PANEL|none|guides"
          + " on|off|passthrough 0-1|head X Y Z [YAW] [PITCH]|move PANEL X Y Z|resize PANEL W"
          + " H|anchors [clear]|reset]";

  private static String usage() {
    return USAGE;
  }

  /** {@code a[0]} is "xr". Main thread. */
  public static String command(String[] a) {
    if (a.length == 1) return status();
    try {
      switch (a[1]) {
        case "info":
          return json(info());
        case "space":
          if (a.length != 3 || !a[2].equals("home") && !a[2].equals("full")) return usage();
          if (front == null) return "error: no activity";
          return fullSpace(front, a[2].equals("full"))
                  == XrExtensionResult.XR_RESULT_IGNORED_ALREADY_APPLIED
              ? "already in " + a[2] + " space"
              : status();
        case "view":
          if (a.length > 5) return usage();
          if (a.length > 2) yaw = number(a[2], -180, 180);
          if (a.length > 3) pitch = number(a[3], -80, 80);
          if (a.length > 4) distance = number(a[4], 0.5f, 4);
          break;
        case "focus":
          if (a.length < 3) return usage();
          String wanted = String.join(" ", Arrays.copyOfRange(a, 2, a.length));
          String before = focus;
          focus = "";
          changed();
          if (!wanted.equals("none")) {
            if (panels().stream().noneMatch(p -> wanted.equalsIgnoreCase(label(p.node)))) {
              focus = before;
              changed();
              return "error: no panel " + wanted + ": " + names();
            }
            focus = wanted;
          }
          break;
        case "guides":
          if (a.length != 3 || !a[2].equals("on") && !a[2].equals("off")) return usage();
          guides = a[2].equals("on");
          break;
        case "passthrough":
          if (a.length != 3) return usage();
          roomOpacity = number(a[2], 0, 1);
          if (front != null) tellState(front);
          break;
        case "head":
          if (a.length == 2) return Perception.head();
          if (a.length < 5 || a.length > 7) return usage();
          Perception.head(
              new float[] {number(a[2], -10, 10), number(a[3], -10, 10), number(a[4], -10, 10)},
              a.length > 5 ? number(a[5], -180, 180) : 0,
              a.length > 6 ? number(a[6], -90, 90) : 0);
          return Perception.head();
        case "move":
          if (a.length < 6) return usage();
          int n = a.length;
          return reform(
              String.join(" ", Arrays.copyOfRange(a, 2, n - 3)),
              true,
              new float[] {
                number(a[n - 3], -100, 100),
                number(a[n - 2], -100, 100),
                number(a[n - 1], -100, 100)
              });
        case "resize":
          if (a.length < 5) return usage();
          return reform(
              String.join(" ", Arrays.copyOfRange(a, 2, a.length - 2)),
              false,
              new float[] {
                number(a[a.length - 2], 0.01f, 100), number(a[a.length - 1], 0.01f, 100), 0
              });
        case "anchors":
          if (a.length == 3 && a[2].equals("clear")) Perception.clearAnchors();
          else if (a.length != 2) return usage();
          return Perception.anchors();
        case "reset":
          if (a.length != 2) return usage();
          reset();
          break;
        default:
          return usage();
      }
    } catch (NumberFormatException e) {
      return "error: " + e.getMessage();
    }
    changed();
    return status();
  }

  /** As at launch, but for the space each activity has. */
  static void reset() {
    yaw = 0;
    pitch = 0;
    distance = DISTANCE;
    focus = "";
    guides = true;
    roomOpacity = 1;
    Perception.reset();
    if (front != null) tellState(front);
    changed();
  }

  private static float number(String v, float from, float to) {
    float f;
    try {
      f = Float.parseFloat(v);
    } catch (NumberFormatException e) {
      throw new NumberFormatException("not a number: " + v);
    }
    if (!(f >= from && f <= to))
      throw new NumberFormatException(v + " is not in " + round(from) + " to " + round(to));
    return f;
  }

  private static String status() {
    if (front == null) return "no activity";
    if (!frontSession().full) return "home space";
    return "full space"
        + (spatial() ? ", panels: " + names() : ", no scene")
        + ", view "
        + round(yaw)
        + " "
        + round(pitch)
        + " "
        + round(distance)
        + (focus.isEmpty() ? "" : ", focus " + focus);
  }

  private static String names() {
    List<String> n = new ArrayList<>();
    for (Placement p : panels()) n.add(label(p.node));
    return n.isEmpty() ? "none" : String.join(", ", n);
  }

  static String round(double v) {
    String s = String.format(Locale.ROOT, "%.3f", v).replaceAll("0+$", "").replaceAll("\\.$", "");
    return s.equals("-0") ? "0" : s;
  }

  static String numbers(float[] v) {
    StringBuilder b = new StringBuilder();
    for (float f : v) b.append(b.isEmpty() ? "" : " ").append(round(f));
    return b.toString();
  }

  /** Maps, lists, strings and numbers as JSON on one line. */
  private static String json(Object v) {
    if (v instanceof Map<?, ?> m) {
      List<String> parts = new ArrayList<>();
      m.forEach((k, x) -> parts.add(json(k) + ":" + json(x)));
      return "{" + String.join(",", parts) + "}";
    }
    if (v instanceof List<?> l)
      return "[" + String.join(",", l.stream().map(XrScene::json).toList()) + "]";
    if (v instanceof Float f) return round(f);
    if (v instanceof String s)
      return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"").replace("\n", "\\n") + "\"";
    return String.valueOf(v);
  }

  private static Map<String, Object> info() {
    Map<String, Object> m = new LinkedHashMap<>();
    Session s = front == null ? null : frontSession();
    m.put("space", s != null && s.full ? "full" : "home");
    m.put("scene", s != null && s.scene != null);
    m.put("yaw", yaw);
    m.put("pitch", pitch);
    m.put("distance", distance);
    m.put("focus", focus.isEmpty() ? null : focus);
    m.put("guides", guides);
    m.put(
        "passthrough",
        front == null ? roomOpacity : state(front).getPassthroughVisibility().getOpacity());
    List<Object> list = new ArrayList<>();
    for (Placement p : panels()) {
      Map<String, Object> o = new LinkedHashMap<>();
      float[] world = p.node.world(),
          metres = sizeInMetres(p.node, p.root),
          at = XrMath.origin(world);
      o.put("name", label(p.node));
      o.put("width", p.root.getWidth());
      o.put("height", p.root.getHeight());
      o.put("metres", List.of(metres[0], metres[1]));
      o.put("position", List.of(at[0], at[1], at[2]));
      Rect r = new Rect(0, 0, p.root.getWidth(), p.root.getHeight());
      p.toScreen(r);
      o.put("bounds", List.of(r.left, r.top, r.right, r.bottom));
      int reform = p.node.reform == null ? 0 : p.node.reform.getEnabledReform();
      o.put("movable", (reform & ReformOptions.ALLOW_MOVE) != 0);
      o.put("resizable", (reform & ReformOptions.ALLOW_RESIZE) != 0);
      list.add(o);
    }
    m.put("panels", list);
    m.putAll(Perception.info());
    return m;
  }
}
