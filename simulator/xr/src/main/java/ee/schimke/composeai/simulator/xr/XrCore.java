package ee.schimke.composeai.simulator.xr;

import android.app.Activity;
import android.app.Application;
import android.content.Context;
import android.content.pm.ActivityInfo;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.os.Build;
import android.view.Display;
import android.view.MotionEvent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import ee.schimke.composeai.simulator.SimulatorHooks;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Live state and scene graph for the simulated Android XR runtime ({@code :simulator-xr}).
 *
 * <p>Owns the active space mode (Home Space vs Full Space), the entity and spatial-panel hierarchy,
 * the orbit viewer camera, simulated ARCore room planes and persisted anchors, and the {@link
 * SimulatorHooks.SpatialDisplayHook} bridge into {@code Displays} and {@code Hierarchy}. Keeps no
 * direct references to {@code androidx.xr.*} types so it can run both inside the sandbox against
 * any Jetpack XR 1.x APK and in plain JVM unit tests.
 */
public final class XrCore implements SimulatorHooks.SpatialDisplayHook {

  /** System property overriding initial XR space mode: {@code auto}, {@code home}, or {@code full}. */
  public static final String SPACE_PROPERTY = "composeai.simulator.xrSpace";

  /** Android manifest property declaring an activity's initial XR space mode. */
  public static final String MANIFEST_START_MODE = "android.window.PROPERTY_XR_ACTIVITY_START_MODE";

  public static final String START_MODE_FULL_MANAGED = "XR_ACTIVITY_START_MODE_FULL_SPACE_MANAGED";
  public static final String START_MODE_FULL_UNMANAGED =
      "XR_ACTIVITY_START_MODE_FULL_SPACE_UNMANAGED";

  /** Default virtual pixels per meter (matches Android XR 2x xhdpi at ~1000 dp/m). */
  public static final float DEFAULT_VIRTUAL_PIXEL_DENSITY = 2000f;

  public static final float DEFAULT_CAMERA_YAW_DEG = 0f;
  public static final float DEFAULT_CAMERA_PITCH_DEG = -4f;
  public static final float DEFAULT_CAMERA_DISTANCE_METERS = 1.6f;

  /** Full set of Jetpack XR {@code SpatialCapabilities} bits (UI | 3D | Passthrough | Env | Audio | Embed). */
  public static final int ALL_SPATIAL_CAPABILITIES = 63;

  /** Node in the simulated SceneCore scene graph (ActivitySpace, Entity, PanelEntity, AnchorEntity). */
  public static final class EntityRecord {
    public final String id;
    public final String name;
    public final boolean isMainPanel;
    public final boolean isPanel;
    public volatile EntityRecord parent;
    public final List<EntityRecord> children = new CopyOnWriteArrayList<>();
    public volatile XrMath.Pose3d localPose = XrMath.Pose3d.IDENTITY;
    public volatile XrMath.Vec3 localScale = XrMath.Vec3.ONE;
    public volatile float localAlpha = 1f;
    public volatile boolean hidden;
    public volatile boolean disposed;
    public volatile CharSequence contentDescription = "";
    public final List<Object> components = new CopyOnWriteArrayList<>();

    // Panel-specific properties (meaningful when isPanel == true).
    public volatile View view;
    public volatile boolean attachedToWindowManager;
    public volatile Context windowContext;
    public volatile int widthPx;
    public volatile int heightPx;
    public volatile float widthMeters;
    public volatile float heightMeters;
    public volatile float cornerRadiusMeters = 0.016f;

    // Anchor-specific state (for AnchorEntity).
    public volatile int anchorState;
    public volatile AnchorRecord boundAnchor;

    EntityRecord(String id, String name, boolean isPanel, boolean isMainPanel) {
      this.id = id;
      this.name = name != null && !name.isEmpty() ? name : id;
      this.isPanel = isPanel;
      this.isMainPanel = isMainPanel;
    }

    public void setParent(EntityRecord nextParent) {
      if (nextParent == this) return;
      EntityRecord prev = this.parent;
      if (prev == nextParent) return;
      if (prev != null) prev.children.remove(this);
      this.parent = nextParent;
      if (nextParent != null && !nextParent.children.contains(this)) {
        nextParent.children.add(this);
      }
    }

    /** World pose in ActivitySpace, composing ancestors (including scale) up to the root. */
    public XrMath.Pose3d worldPose() {
      if (boundAnchor != null && !boundAnchor.detached) {
        return boundAnchor.pose;
      }
      XrMath.Pose3d result = localPose;
      EntityRecord cursor = parent;
      int guard = 0;
      while (cursor != null && guard++ < 64) {
        XrMath.Pose3d scaled = new XrMath.Pose3d(result.pos.mul(cursor.localScale), result.rot);
        if (cursor.boundAnchor != null && !cursor.boundAnchor.detached) {
          result = cursor.boundAnchor.pose.compose(scaled);
          break;
        }
        result = cursor.localPose.compose(scaled);
        cursor = cursor.parent;
      }
      return result;
    }

    /** Effective scale in ActivitySpace. */
    public XrMath.Vec3 worldScale() {
      XrMath.Vec3 result = localScale;
      EntityRecord cursor = parent;
      int guard = 0;
      while (cursor != null && guard++ < 64) {
        result = result.mul(cursor.localScale);
        cursor = cursor.parent;
      }
      return result;
    }

    /** Effective alpha in ActivitySpace. */
    public float effectiveAlpha() {
      float result = localAlpha;
      EntityRecord cursor = parent;
      int guard = 0;
      while (cursor != null && guard++ < 64) {
        result *= cursor.localAlpha;
        cursor = cursor.parent;
      }
      return Math.max(0f, Math.min(1f, result));
    }

    /** Whether this entity or any ancestor is hidden or disposed. */
    public boolean isEffectivelyHidden() {
      if (disposed || hidden) return true;
      EntityRecord cursor = parent;
      int guard = 0;
      while (cursor != null && guard++ < 64) {
        if (cursor.disposed || cursor.hidden) return true;
        cursor = cursor.parent;
      }
      return false;
    }
  }

  /** Simulated ARCore plane in the room (floor, walls, table). */
  public static final class PlaneRecord {
    public final String id;
    public final String type; // HORIZONTAL_UPWARD_FACING | HORIZONTAL_DOWNWARD_FACING | VERTICAL
    public final String label; // FLOOR | WALL | CEILING | TABLE | UNKNOWN
    public final XrMath.Pose3d pose;
    public final float extentX;
    public final float extentZ;

    PlaneRecord(
        String id, String type, String label, XrMath.Pose3d pose, float extentX, float extentZ) {
      this.id = id;
      this.type = type;
      this.label = label;
      this.pose = pose;
      this.extentX = extentX;
      this.extentZ = extentZ;
    }
  }

  /** Simulated ARCore anchor (ephemeral or locally persisted by UUID). */
  public static final class AnchorRecord {
    public volatile XrMath.Pose3d pose;
    public volatile UUID uuid;
    public volatile boolean persisted;
    public volatile boolean detached;

    AnchorRecord(XrMath.Pose3d pose, UUID uuid, boolean persisted) {
      this.pose = pose != null ? pose : XrMath.Pose3d.IDENTITY;
      this.uuid = uuid;
      this.persisted = persisted;
    }
  }

  /** Listener notified when space mode, passthrough, or perception state changes. */
  public interface StateListener {
    void onSpaceChanged(boolean fullSpace);

    default void onPassthroughChanged(float opacity) {}

    default void onPerceptionChanged() {}
  }

  private static volatile XrCore current;

  private final Application application;
  private final XrCompositor compositor;
  private final AtomicInteger nextEntityId = new AtomicInteger(1);
  private final List<StateListener> listeners = new CopyOnWriteArrayList<>();

  // Scene graph & panels.
  private final EntityRecord activitySpace = new EntityRecord("activity-space", "ActivitySpace", false, false);
  private final EntityRecord mainPanel = new EntityRecord("main-panel", "MainPanel", true, true);
  private final List<EntityRecord> panels = new CopyOnWriteArrayList<>();
  private volatile WeakReference<Activity> activeActivity = new WeakReference<>(null);
  private volatile boolean sessionActive;
  private volatile boolean fullSpace;
  private volatile float virtualPixelDensity = DEFAULT_VIRTUAL_PIXEL_DENSITY;
  private volatile float passthroughOpacity = 1.0f;

  // Orbit viewer camera & presentation.
  private volatile float cameraYawDeg = DEFAULT_CAMERA_YAW_DEG;
  private volatile float cameraPitchDeg = DEFAULT_CAMERA_PITCH_DEG;
  private volatile float cameraDistanceMeters = DEFAULT_CAMERA_DISTANCE_METERS;
  private volatile String focusedPanel = "";
  private volatile boolean showRoomGuides = true;

  // Simulated ARCore perception state.
  private volatile XrMath.Pose3d headPose =
      new XrMath.Pose3d(new XrMath.Vec3(0f, 0f, 1.5f), XrMath.Quat.IDENTITY);
  private final List<PlaneRecord> planes = new CopyOnWriteArrayList<>();
  private final List<AnchorRecord> anchors = new CopyOnWriteArrayList<>();
  private final Map<UUID, XrMath.Pose3d> persistedAnchors =
      Collections.synchronizedMap(new LinkedHashMap<>());

  XrCore(Application application, boolean initialFullSpace) {
    this.application = application;
    this.fullSpace = initialFullSpace;
    this.compositor = new XrCompositor(this);
    this.mainPanel.setParent(activitySpace);
    this.mainPanel.widthPx = 2048;
    this.mainPanel.heightPx = 1280;
    this.mainPanel.widthMeters = 2048f / virtualPixelDensity;
    this.mainPanel.heightMeters = 1280f / virtualPixelDensity;
    this.panels.add(mainPanel);
    seedDefaultRoomPlanes();
  }

  /** Installs the singleton {@link XrCore} and hooks it into {@link SimulatorHooks}. */
  public static XrCore install(Application app) {
    boolean startFull = resolveInitialFullSpace(app);
    XrCore core = new XrCore(app, startFull);
    current = core;
    SimulatorHooks.setSpatialDisplayHook(core);
    return core;
  }

  /** Installs an isolated {@link XrCore} without an Android {@link Application} (for JVM tests). */
  static XrCore installForTest(boolean initialFullSpace) {
    XrCore core = new XrCore(null, initialFullSpace);
    current = core;
    SimulatorHooks.setSpatialDisplayHook(core);
    return core;
  }

  /** Tears down the active {@link XrCore} and detaches from {@link SimulatorHooks}. */
  public static void uninstall() {
    XrCore prev = current;
    current = null;
    SimulatorHooks.setSpatialDisplayHook(null);
    if (prev != null) {
      prev.disposeAllPanels();
    }
  }

  public static XrCore current() {
    return current;
  }

  public static boolean isEnabled() {
    return current != null;
  }

  private static boolean resolveInitialFullSpace(Application app) {
    String prop = System.getProperty(SPACE_PROPERTY, "auto");
    if ("full".equalsIgnoreCase(prop) || "true".equalsIgnoreCase(prop)) return true;
    if ("home".equalsIgnoreCase(prop) || "false".equalsIgnoreCase(prop)) return false;
    if (app == null) return false;
    return manifestRequestsFullSpace(app);
  }

  private static boolean manifestRequestsFullSpace(Application app) {
    if (Build.VERSION.SDK_INT < 31) return false;
    try {
      PackageManager pm = app.getPackageManager();
      if (pm == null) return false;
      String pkg = app.getPackageName();
      if (isFullSpaceStartMode(readAppProperty(pm, pkg))) return true;
      android.content.Intent launch = pm.getLaunchIntentForPackage(pkg);
      if (launch != null && launch.getComponent() != null) {
        if (isFullSpaceStartMode(readActivityProperty(pm, launch.getComponent()))) return true;
      }
      ActivityInfo[] activities =
          pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES).activities;
      if (activities != null) {
        for (ActivityInfo info : activities) {
          android.content.ComponentName cn =
              new android.content.ComponentName(info.packageName, info.name);
          if (isFullSpaceStartMode(readActivityProperty(pm, cn))) return true;
        }
      }
    } catch (Throwable ignored) {
      // Manifest property absent or unsupported on this API level.
    }
    return false;
  }

  private static String readAppProperty(PackageManager pm, String pkg) {
    try {
      PackageManager.Property prop = pm.getProperty(MANIFEST_START_MODE, pkg);
      return prop != null ? prop.getString() : null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static String readActivityProperty(
      PackageManager pm, android.content.ComponentName component) {
    try {
      PackageManager.Property prop = pm.getProperty(MANIFEST_START_MODE, component);
      return prop != null ? prop.getString() : null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static boolean isFullSpaceStartMode(String mode) {
    return START_MODE_FULL_MANAGED.equals(mode) || START_MODE_FULL_UNMANAGED.equals(mode);
  }

  private void seedDefaultRoomPlanes() {
    planes.clear();
    // Floor at y = -1.2m, horizontal upward-facing (normal +Y).
    planes.add(
        new PlaneRecord(
            "floor",
            "HORIZONTAL_UPWARD_FACING",
            "FLOOR",
            new XrMath.Pose3d(new XrMath.Vec3(0f, -1.2f, -0.5f), XrMath.Quat.IDENTITY),
            6.0f,
            6.0f));
    // Front wall at z = -2.2m, vertical facing +Z (local +Y rotated +90 deg around +X -> +Z).
    planes.add(
        new PlaneRecord(
            "wall-front",
            "VERTICAL",
            "WALL",
            new XrMath.Pose3d(
                new XrMath.Vec3(0f, 0.2f, -2.2f),
                XrMath.Quat.fromAxisAngle(new XrMath.Vec3(1f, 0f, 0f), (float) (Math.PI * 0.5))),
            5.0f,
            2.8f));
    // Left wall at x = -2.5m, vertical facing +X (local +Y rotated -90 deg around +Z -> +X).
    planes.add(
        new PlaneRecord(
            "wall-left",
            "VERTICAL",
            "WALL",
            new XrMath.Pose3d(
                new XrMath.Vec3(-2.5f, 0.2f, -0.5f),
                XrMath.Quat.fromAxisAngle(new XrMath.Vec3(0f, 0f, 1f), (float) (-Math.PI * 0.5))),
            2.8f,
            5.0f));
    // Right wall at x = +2.5m, vertical facing -X (local +Y rotated +90 deg around +Z -> -X).
    planes.add(
        new PlaneRecord(
            "wall-right",
            "VERTICAL",
            "WALL",
            new XrMath.Pose3d(
                new XrMath.Vec3(2.5f, 0.2f, -0.5f),
                XrMath.Quat.fromAxisAngle(new XrMath.Vec3(0f, 0f, 1f), (float) (Math.PI * 0.5))),
            2.8f,
            5.0f));
    // Desk/table surface at y = -0.45m in front of the user.
    planes.add(
        new PlaneRecord(
            "table",
            "HORIZONTAL_UPWARD_FACING",
            "TABLE",
            new XrMath.Pose3d(new XrMath.Vec3(0f, -0.45f, -0.9f), XrMath.Quat.IDENTITY),
            1.4f,
            0.8f));
  }

  // ---------------------------------------------------------------------------------------------
  // Session & space-mode management

  public void attachSession(Activity activity) {
    this.activeActivity = new WeakReference<>(activity);
    this.sessionActive = true;
    if (activity != null && activity.getResources() != null) {
      android.util.DisplayMetrics dm = activity.getResources().getDisplayMetrics();
      if (dm != null && dm.widthPixels > 0 && dm.heightPixels > 0) {
        mainPanel.widthPx = dm.widthPixels;
        mainPanel.heightPx = dm.heightPixels;
        mainPanel.widthMeters = dm.widthPixels / virtualPixelDensity;
        mainPanel.heightMeters = dm.heightPixels / virtualPixelDensity;
      }
    }
  }

  public void detachSession() {
    this.sessionActive = false;
    disposeAllPanels();
  }

  public void addListener(StateListener listener) {
    if (listener != null && !listeners.contains(listener)) {
      listeners.add(listener);
    }
  }

  public void removeListener(StateListener listener) {
    listeners.remove(listener);
  }

  public boolean isFullSpace() {
    return fullSpace;
  }

  public boolean isSessionActive() {
    return sessionActive;
  }

  public int spatialCapabilitiesMask() {
    return fullSpace ? ALL_SPATIAL_CAPABILITIES : 0;
  }

  public float virtualPixelDensity() {
    return virtualPixelDensity;
  }

  public float passthroughOpacity() {
    return passthroughOpacity;
  }

  public void setPassthroughOpacity(float opacity) {
    float clamped = Float.isNaN(opacity) ? 1.0f : Math.max(0f, Math.min(1f, opacity));
    if (Math.abs(clamped - this.passthroughOpacity) < 1e-4f) return;
    this.passthroughOpacity = clamped;
    for (StateListener l : listeners) l.onPassthroughChanged(clamped);
  }

  public void requestFullSpaceMode() {
    setFullSpace(true);
  }

  public void requestHomeSpaceMode() {
    setFullSpace(false);
  }

  public void setFullSpace(boolean nextFullSpace) {
    boolean changed = this.fullSpace != nextFullSpace;
    this.fullSpace = nextFullSpace;
    if (!nextFullSpace) {
      // Returning to Home Space makes the main activity window visible again.
      mainPanel.hidden = false;
    }
    syncPanelVisibility();
    markProjectionDirty();
    if (changed) {
      for (StateListener l : listeners) l.onSpaceChanged(nextFullSpace);
    }
  }

  public EntityRecord activitySpace() {
    return activitySpace;
  }

  public EntityRecord mainPanel() {
    return mainPanel;
  }

  public EntityRecord createEntity(String name, XrMath.Pose3d pose, EntityRecord parent) {
    String id = "entity-" + nextEntityId.getAndIncrement();
    EntityRecord record = new EntityRecord(id, name, false, false);
    record.localPose = pose != null ? pose : XrMath.Pose3d.IDENTITY;
    record.setParent(parent != null ? parent : activitySpace);
    return record;
  }

  public EntityRecord createAnchorEntity() {
    String id = "anchor-entity-" + nextEntityId.getAndIncrement();
    EntityRecord record = new EntityRecord(id, id, false, false);
    record.setParent(activitySpace);
    return record;
  }

  public EntityRecord createPanelEntity(
      Context context,
      XrMath.Pose3d pose,
      View view,
      int widthPx,
      int heightPx,
      float widthMeters,
      float heightMeters,
      String name,
      EntityRecord parent) {
    String id = "panel-" + nextEntityId.getAndIncrement();
    EntityRecord record = new EntityRecord(id, name, true, false);
    record.localPose = pose != null ? pose : XrMath.Pose3d.IDENTITY;
    record.setParent(parent != null ? parent : activitySpace);
    record.view = view;
    record.windowContext = context;
    int pxW = widthPx > 0 ? widthPx : Math.max(1, Math.round(widthMeters * virtualPixelDensity));
    int pxH = heightPx > 0 ? heightPx : Math.max(1, Math.round(heightMeters * virtualPixelDensity));
    record.widthPx = pxW;
    record.heightPx = pxH;
    record.widthMeters = widthMeters > 0f ? widthMeters : pxW / virtualPixelDensity;
    record.heightMeters = heightMeters > 0f ? heightMeters : pxH / virtualPixelDensity;
    panels.add(record);
    attachPanelView(record);
    markProjectionDirty();
    return record;
  }

  public void updatePanelSizePixels(EntityRecord record, int widthPx, int heightPx) {
    if (record == null || widthPx <= 0 || heightPx <= 0) return;
    record.widthPx = widthPx;
    record.heightPx = heightPx;
    record.widthMeters = widthPx / virtualPixelDensity;
    record.heightMeters = heightPx / virtualPixelDensity;
    updatePanelWindowLayout(record);
    markProjectionDirty();
  }

  public void updatePanelSizeMeters(EntityRecord record, float widthMeters, float heightMeters) {
    if (record == null || widthMeters <= 0f || heightMeters <= 0f) return;
    record.widthMeters = widthMeters;
    record.heightMeters = heightMeters;
    record.widthPx = Math.max(1, Math.round(widthMeters * virtualPixelDensity));
    record.heightPx = Math.max(1, Math.round(heightMeters * virtualPixelDensity));
    updatePanelWindowLayout(record);
    markProjectionDirty();
  }

  public void disposeEntity(EntityRecord record) {
    if (record == null || record.disposed) return;
    record.disposed = true;
    record.setParent(null);
    if (record.isPanel && !record.isMainPanel) {
      panels.remove(record);
      detachPanelView(record);
    }
    markProjectionDirty();
  }

  private void disposeAllPanels() {
    List<EntityRecord> toRemove = new ArrayList<>();
    for (EntityRecord p : panels) {
      if (!p.isMainPanel) toRemove.add(p);
    }
    for (EntityRecord p : toRemove) {
      disposeEntity(p);
    }
    mainPanel.hidden = false;
  }

  private void attachPanelView(EntityRecord record) {
    if (record.view == null || record.attachedToWindowManager) return;
    try {
      Context ctx = record.windowContext != null ? record.windowContext : activeActivity.get();
      if (ctx == null) return;
      WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
      if (wm == null) return;
      WindowManager.LayoutParams lp = new WindowManager.LayoutParams();
      lp.width = record.widthPx;
      lp.height = record.heightPx;
      lp.type = WindowManager.LayoutParams.TYPE_APPLICATION_PANEL;
      lp.flags =
          WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
              | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS;
      lp.format = PixelFormat.TRANSLUCENT;
      lp.setTitle("XR:" + record.name);
      Activity activity = activeActivity.get();
      if (activity != null && activity.getWindow() != null && activity.getWindow().getDecorView() != null) {
        lp.token = activity.getWindow().getDecorView().getWindowToken();
      }
      wm.addView(record.view, lp);
      record.attachedToWindowManager = true;
      applyPanelViewVisibility(record);
    } catch (Throwable ignored) {
      // Plain JVM unit test or headless context without a live WindowManager.
    }
  }

  /**
   * Synchronizes every spatial panel's WindowManager view visibility with the current space mode
   * and entity visibility. In Home Space only the main activity window is visible, so undisposed
   * spatial panels must stay {@link View#GONE} rather than floating over the 2D activity.
   */
  public void syncPanelVisibility() {
    for (EntityRecord p : panels) {
      if (!p.isMainPanel && p.view != null) {
        applyPanelViewVisibility(p);
      }
    }
  }

  private void applyPanelViewVisibility(EntityRecord record) {
    View view = record.view;
    if (view == null) return;
    int target =
        (fullSpace && !record.disposed && !record.isEffectivelyHidden())
            ? View.VISIBLE
            : View.GONE;
    Runnable apply =
        () -> {
          if (view.getVisibility() != target) {
            view.setVisibility(target);
          }
        };
    try {
      android.os.Looper main = android.os.Looper.getMainLooper();
      if (main != null && android.os.Looper.myLooper() != main) {
        new android.os.Handler(main).post(apply);
      } else {
        apply.run();
      }
    } catch (Throwable ignored) {
      // Plain JVM unit test without Android Looper.
      try {
        apply.run();
      } catch (Throwable ignoredAgain) {
        // Stub View in plain JVM test.
      }
    }
  }

  private void updatePanelWindowLayout(EntityRecord record) {
    if (!record.attachedToWindowManager || record.view == null) return;
    try {
      Context ctx = record.windowContext != null ? record.windowContext : activeActivity.get();
      if (ctx == null) return;
      WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
      if (wm == null) return;
      android.view.ViewGroup.LayoutParams raw = record.view.getLayoutParams();
      if (raw instanceof WindowManager.LayoutParams) {
        WindowManager.LayoutParams lp = (WindowManager.LayoutParams) raw;
        if (lp.width != record.widthPx || lp.height != record.heightPx) {
          lp.width = record.widthPx;
          lp.height = record.heightPx;
          wm.updateViewLayout(record.view, lp);
        }
      }
    } catch (Throwable ignored) {
      // View detached or unavailable.
    }
  }

  private void detachPanelView(EntityRecord record) {
    if (!record.attachedToWindowManager || record.view == null) return;
    record.attachedToWindowManager = false;
    try {
      Context ctx = record.windowContext != null ? record.windowContext : activeActivity.get();
      if (ctx == null) return;
      WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
      if (wm != null) wm.removeViewImmediate(record.view);
    } catch (Throwable ignored) {
      // Already removed.
    }
  }

  View resolvePanelView(EntityRecord panel) {
    if (!panel.isMainPanel) return panel.view;
    Activity activity = activeActivity.get();
    if (activity == null) return panel.view;
    Window window = activity.getWindow();
    return window != null ? window.getDecorView() : null;
  }

  public List<EntityRecord> allPanels() {
    return Collections.unmodifiableList(new ArrayList<>(panels));
  }

  public List<EntityRecord> visiblePanels() {
    List<EntityRecord> out = new ArrayList<>();
    for (EntityRecord p : panels) {
      if (!fullSpace && !p.isMainPanel) continue;
      if (!p.isEffectivelyHidden()) out.add(p);
    }
    return out;
  }

  // ---------------------------------------------------------------------------------------------
  // ARCore perception state

  public XrMath.Pose3d headPose() {
    return headPose;
  }

  public void setHeadPose(XrMath.Pose3d pose) {
    if (pose == null) return;
    this.headPose = pose;
    notifyPerceptionChanged();
  }

  public List<PlaneRecord> planes() {
    return Collections.unmodifiableList(planes);
  }

  public AnchorRecord createAnchor(XrMath.Pose3d pose) {
    AnchorRecord anchor = new AnchorRecord(pose, null, false);
    anchors.add(anchor);
    notifyPerceptionChanged();
    return anchor;
  }

  public void persistAnchor(AnchorRecord anchor) {
    if (anchor == null || anchor.detached) return;
    if (anchor.uuid == null) anchor.uuid = UUID.randomUUID();
    anchor.persisted = true;
    persistedAnchors.put(anchor.uuid, anchor.pose);
    notifyPerceptionChanged();
  }

  public List<UUID> persistedAnchorUuids() {
    synchronized (persistedAnchors) {
      return new ArrayList<>(persistedAnchors.keySet());
    }
  }

  public AnchorRecord loadAnchor(UUID uuid) {
    if (uuid == null) return null;
    XrMath.Pose3d pose = persistedAnchors.get(uuid);
    if (pose == null) return null;
    AnchorRecord anchor = new AnchorRecord(pose, uuid, true);
    anchors.add(anchor);
    notifyPerceptionChanged();
    return anchor;
  }

  public void unpersistAnchor(UUID uuid) {
    if (uuid == null) return;
    persistedAnchors.remove(uuid);
    for (AnchorRecord a : anchors) {
      if (uuid.equals(a.uuid)) {
        a.persisted = false;
      }
    }
    notifyPerceptionChanged();
  }

  public void detachAnchor(AnchorRecord anchor) {
    if (anchor == null) return;
    anchor.detached = true;
    anchors.remove(anchor);
    notifyPerceptionChanged();
  }

  public void clearPersistedData() {
    persistedAnchors.clear();
    anchors.clear();
    notifyPerceptionChanged();
  }

  private void notifyPerceptionChanged() {
    for (StateListener l : listeners) l.onPerceptionChanged();
  }

  // ---------------------------------------------------------------------------------------------
  // Camera & presentation state

  public float cameraYawDeg() {
    return cameraYawDeg;
  }

  public float cameraPitchDeg() {
    return cameraPitchDeg;
  }

  public float cameraDistanceMeters() {
    return cameraDistanceMeters;
  }

  public String focusedPanel() {
    return focusedPanel;
  }

  public boolean showRoomGuides() {
    return showRoomGuides;
  }

  public void resetCamera() {
    cameraYawDeg = DEFAULT_CAMERA_YAW_DEG;
    cameraPitchDeg = DEFAULT_CAMERA_PITCH_DEG;
    cameraDistanceMeters = DEFAULT_CAMERA_DISTANCE_METERS;
    focusedPanel = "";
    markProjectionDirty();
  }

  public void markProjectionDirty() {
    compositor.invalidate();
  }

  // ---------------------------------------------------------------------------------------------
  // SimulatorHooks.SpatialDisplayHook

  @Override
  public boolean isActive(int displayId) {
    return displayId == Display.DEFAULT_DISPLAY && fullSpace && sessionActive;
  }

  @Override
  public Bitmap capture(int displayId, int widthPx, int heightPx) {
    if (!isActive(displayId)) return null;
    return compositor.capture(displayId, widthPx, heightPx);
  }

  @Override
  public boolean inject(MotionEvent event, int displayId) {
    if (!isActive(displayId)) return false;
    return compositor.inject(event, displayId);
  }

  @Override
  public boolean isHiddenMainRoot(View root) {
    if (!fullSpace || !sessionActive || root == null) return false;
    View mainView = resolvePanelView(mainPanel);
    return mainView != null && root == mainView && mainPanel.isEffectivelyHidden();
  }

  @Override
  public boolean isSpatialPanelRoot(View root) {
    if (!fullSpace || !sessionActive || root == null) return false;
    for (EntityRecord p : panels) {
      View v = resolvePanelView(p);
      if (v == root) return true;
    }
    return false;
  }

  @Override
  public void beginHierarchy(int displayId) {
    if (isActive(displayId)) {
      compositor.refreshProjections();
    }
  }

  @Override
  public boolean mapSpatialRootRect(View root, Rect rect) {
    if (!fullSpace || !sessionActive || root == null || rect == null) return true;
    return compositor.mapRootRect(root, rect);
  }

  // ---------------------------------------------------------------------------------------------
  // Control-channel `xr` command and panel state

  public JSONObject command(JSONObject payload) throws JSONException {
    if (payload != null) {
      String action = payload.optString("action", "");
      if (!action.isEmpty()) {
        switch (action) {
          case "reset":
            resetCamera();
            break;
          case "enter_full_space":
            setFullSpace(true);
            break;
          case "enter_home_space":
            setFullSpace(false);
            break;
          case "clear_anchors":
            clearPersistedData();
            break;
          default:
            throw new IllegalArgumentException(
                "unknown xr action: "
                    + action
                    + " (expected reset, enter_full_space, enter_home_space, clear_anchors)");
        }
      }
      if (payload.has("space")) {
        String space = payload.getString("space");
        if ("full".equalsIgnoreCase(space)) setFullSpace(true);
        else if ("home".equalsIgnoreCase(space)) setFullSpace(false);
        else throw new IllegalArgumentException("space must be 'home' or 'full', not " + space);
      }
      if (payload.has("fullSpace")) {
        setFullSpace(payload.getBoolean("fullSpace"));
      }
      if (payload.has("yaw")) {
        cameraYawDeg = clamp((float) payload.getDouble("yaw"), -180f, 180f);
      }
      if (payload.has("pitch")) {
        cameraPitchDeg = clamp((float) payload.getDouble("pitch"), -60f, 60f);
      }
      if (payload.has("distance")) {
        cameraDistanceMeters = clamp((float) payload.getDouble("distance"), 0.5f, 4.0f);
      }
      if (payload.has("focus")) {
        String f = payload.optString("focus", "");
        focusedPanel = "none".equalsIgnoreCase(f) ? "" : f.trim();
      }
      if (payload.has("roomGuides")) {
        showRoomGuides = payload.getBoolean("roomGuides");
      }
      markProjectionDirty();
      if (payload.has("passthroughOpacity")) {
        setPassthroughOpacity((float) payload.getDouble("passthroughOpacity"));
      }
      if (payload.has("head")) {
        JSONObject h = payload.getJSONObject("head");
        XrMath.Vec3 pos =
            new XrMath.Vec3(
                (float) h.optDouble("x", headPose.pos.x),
                (float) h.optDouble("y", headPose.pos.y),
                (float) h.optDouble("z", headPose.pos.z));
        XrMath.Quat rot =
            h.has("yaw") || h.has("pitch")
                ? XrMath.Quat.fromYawPitchDegrees(
                    (float) h.optDouble("yaw", 0.0), (float) h.optDouble("pitch", 0.0))
                : headPose.rot;
        setHeadPose(new XrMath.Pose3d(pos, rot));
      }
    }
    return describe();
  }

  public JSONObject describe() throws JSONException {
    JSONArray panelList = new JSONArray();
    int visibleCount = 0;
    for (EntityRecord p : panels) {
      boolean hidden = p.isEffectivelyHidden() || (!fullSpace && !p.isMainPanel);
      if (!hidden) visibleCount++;
      XrMath.Pose3d wp = p.worldPose();
      panelList.put(
          new JSONObject()
              .put("id", p.id)
              .put("name", p.name)
              .put("main", p.isMainPanel)
              .put("hidden", hidden)
              .put("widthPx", p.widthPx)
              .put("heightPx", p.heightPx)
              .put("widthMeters", round3(p.widthMeters))
              .put("heightMeters", round3(p.heightMeters))
              .put("x", round3(wp.pos.x))
              .put("y", round3(wp.pos.y))
              .put("z", round3(wp.pos.z)));
    }
    JSONObject head =
        new JSONObject()
            .put("x", round3(headPose.pos.x))
            .put("y", round3(headPose.pos.y))
            .put("z", round3(headPose.pos.z))
            .put("yaw", round2(headPose.rot.yawDegrees()))
            .put("pitch", round2(headPose.rot.pitchDegrees()));
    return new JSONObject()
        .put("space", fullSpace ? "full" : "home")
        .put("fullSpace", fullSpace)
        .put("sessionActive", sessionActive)
        .put("yaw", Math.round(cameraYawDeg))
        .put("pitch", Math.round(cameraPitchDeg))
        .put("distance", round2(cameraDistanceMeters))
        .put("focus", focusedPanel.isEmpty() ? "none" : focusedPanel)
        .put("roomGuides", showRoomGuides)
        .put("passthroughOpacity", round2(passthroughOpacity))
        .put("head", head)
        .put("visiblePanels", visibleCount)
        .put("panels", panelList)
        .put("planes", planes.size())
        .put("anchors", anchors.size())
        .put("persistedAnchors", persistedAnchors.size());
  }

  private static float clamp(float v, float min, float max) {
    return Math.max(min, Math.min(max, v));
  }

  private static double round2(float v) {
    return Math.round(v * 100.0) / 100.0;
  }

  private static double round3(float v) {
    return Math.round(v * 1000.0) / 1000.0;
  }

  @Override
  public String toString() {
    return String.format(
        Locale.ROOT,
        "XrCore(space=%s, session=%s, panels=%d)",
        fullSpace ? "full" : "home",
        sessionActive,
        panels.size());
  }
}
