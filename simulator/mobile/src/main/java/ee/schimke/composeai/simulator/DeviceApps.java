package ee.schimke.composeai.simulator;

import android.app.Activity;
import android.app.Application;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ResolveInfo;
import android.content.res.Configuration;
import android.view.Display;
import java.awt.AWTEvent;
import java.awt.GraphicsEnvironment;
import java.awt.Toolkit;
import java.awt.Window;
import java.awt.event.WindowEvent;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import javax.swing.JPanel;
import javax.swing.SwingUtilities;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowActivity;
import org.robolectric.simulator.SimulatorPanelRegistry;

/**
 * Which of the device's apps is on screen, when a device runs several ({@code --app phone:a.apk
 * --app phone:b.apk}). Each app runs in a simulator JVM of its own, as each runs in a process of its
 * own; the device's screen shows one of them. The app on screen starts the launch on screen, the
 * others in the background ({@link #BACKGROUND_PROPERTY}), with no activity until one is started.
 *
 * <p>An app comes to the screen when its icon on the home screen is tapped, when another app starts
 * one of its activities (an explicit intent, or one only it handles), or with the {@code foreground}
 * command. It tells the device's other apps over the {@link DeviceBus}, and the one that was on
 * screen goes to the background as an app does on {@code HOME}: its top activity is paused and
 * stopped, and its windows are hidden. The app coming forward shows its windows where the other's
 * were, and resumes its task, or starts its launcher activity, or the intent it was handed.
 *
 * <p>Two apps can share the screen ({@code split}, or Split screen on another app's icon): the
 * display is cut in two along its longer side, where a foldable folds. Each app's display becomes
 * its half, as its window's bounds and configuration do on a device, with no fold running through
 * it; its activities are in multi-window mode ({@code isInMultiWindowMode}, {@code
 * onMultiWindowModeChanged}) and both stay resumed. In a window the second app's opens beside the
 * first's. The split ends when either app goes to the background or another comes on screen, and
 * the app left on screen gets the whole display back, its preset and fold included.
 *
 * <p>An activity of another app started for a result runs in that app as part of the caller's
 * task: when it finishes, or is torn down, its result ({@code RESULT_CANCELED} without one) and
 * data come back to the caller's {@code onActivityResult}, and the caller comes back on screen, as
 * the task does on a device (each report is an {@code activityResult} event). The intent reaches
 * the other app marshalled ({@link Parcels}), its extras typed, and the activity started for a
 * result names the requester in {@code getCallingActivity()} and {@code getCallingPackage()}.
 *
 * <p>An app's other processes ({@code android:process}) take the screen the same way: an activity
 * declared in one runs there, which comes on screen, and each is addressed by its bus address
 * ({@code <package>:remote}) where another app is by its package. Started there without asking for
 * a result, it is in the starting process's task, as on a device: when the process's last activity
 * finishes, the process that started it comes back on screen.
 * Runs on the main thread.
 */
final class DeviceApps {

  /** Set for each app but the first of a device: it starts in the background. */
  static final String BACKGROUND_PROPERTY = "composeai.simulator.device.background";

  /** The bus event that moves the screen: {@code to}, and the {@code intent} and {@code window}. */
  private static final String EVENT = "foreground";

  /**
   * The bus event that names an app on the home screen: each app's label is a resource of its
   * own, which only its process reads, so each tells the others its own ({@code label}).
   */
  private static final String LABEL = "label";

  /**
   * The bus request that carries an activity's result back to the app that started it: {@code id},
   * {@code resultCode}, {@code data}, and whether the finishing app was on screen.
   */
  private static final String RESULT = "activityResult";

  private static volatile DeviceApps current;

  /** The other apps' labels, by package, as they have told them. */
  private static final Map<String, String> labels = new ConcurrentHashMap<>();

  private final Application app;
  private final Navigator navigator;
  private final Protocol protocol;
  private final DeviceDisplay display;
  private HomeScreen home;

  /** While the screen is split: this app's side, {@code first} or {@code second}; else null. */
  private String side;

  /** The app on the split screen's other side. */
  private String partner;

  /** Whether the split screen's halves are side by side, rather than one above the other. */
  private boolean sideBySide;

  /** This app's screen as it is drawn now, for the other half of a split screen's screenshot. */
  private java.util.function.Supplier<android.graphics.Bitmap> screen;

  /** The bus request for the other half of a split screen's screenshot: its PNG. */
  private static final String SCREENSHOT = "screenshot";

  /** The whole display, given back when the split ends. */
  private DeviceDisplay.Saved whole;

  /** Whether the app's activities are in multi-window mode, new ones included. */
  private static volatile boolean multiWindow;
  private volatile boolean onScreen = !Boolean.getBoolean(BACKGROUND_PROPERTY);

  /**
   * Another of the app's processes, whose activity started this process's task: it comes back on
   * screen when that task empties, as the task's activity below would. Kept while this process is
   * in the background, as the task is; cleared when the task empties.
   */
  private volatile String returnTo;

  /** An activity this app started in another app for a result, waiting for that result. */
  private static final class Pending {
    final Activity requester;
    /** The requester's entry's intent, which finds it again once re-created. */
    final Intent request;
    final int requestCode;
    /** For the system's own request (a credential provider's activity): told the result. */
    final java.util.function.BiConsumer<Integer, Intent> callback;

    Pending(Activity requester, Intent request, int requestCode) {
      this.requester = requester;
      this.request = request;
      this.requestCode = requestCode;
      this.callback = null;
    }

    Pending(java.util.function.BiConsumer<Integer, Intent> callback) {
      this.requester = null;
      this.request = null;
      this.requestCode = -1;
      this.callback = callback;
    }
  }

  private final Map<Long, Pending> pending = new ConcurrentHashMap<>();
  private final java.util.concurrent.atomic.AtomicLong nextResult =
      new java.util.concurrent.atomic.AtomicLong(1);

  /** The windows hidden while in the background, shown again on coming forward. */
  private final Set<Window> hidden = new LinkedHashSet<>();

  DeviceApps(Application app, Navigator navigator, Protocol protocol, DeviceDisplay display) {
    this.app = app;
    this.navigator = navigator;
    this.protocol = protocol;
    this.display = display;
    current = this;
    if (!DeviceBus.enabled()) return;
    // Every activity created while the screen is split is in multi-window mode from onCreate,
    // those a configuration change re-creates included.
    app.registerActivityLifecycleCallbacks(
        new Application.ActivityLifecycleCallbacks() {
          @Override
          public void onActivityPreCreated(Activity activity, android.os.Bundle state) {
            if (multiWindow && !(activity instanceof PhoneHome) && onDefaultDisplay(activity)) {
              ShadowActivity shadow = Shadow.extract(activity);
              shadow.setInMultiWindowMode(true);
            }
          }

          @Override
          public void onActivityCreated(Activity activity, android.os.Bundle state) {}

          @Override
          public void onActivityStarted(Activity activity) {}

          @Override
          public void onActivityResumed(Activity activity) {}

          @Override
          public void onActivityPaused(Activity activity) {}

          @Override
          public void onActivityStopped(Activity activity) {}

          @Override
          public void onActivitySaveInstanceState(Activity activity, android.os.Bundle state) {}

          @Override
          public void onActivityDestroyed(Activity activity) {}
        });
    navigator.addSystemUi(this::handle);
    Credentials.providerUi = this::startPendingForResult;
    preloadIndex();
    DeviceBus.onBroadcast(EVENT, this::heard);
    DeviceBus.onBroadcast(LABEL, this::heardLabel);
    DeviceBus.on(
        RESULT,
        (from, body, reply) -> {
          activityResult(from, body);
          reply.send(new JSONObject());
        });
    if (!GraphicsEnvironment.isHeadless()) {
      // An app in the background keeps its windows hidden: those open as it starts, and any it
      // opens later (a secondary display's), whether or not it started on screen.
      Toolkit.getDefaultToolkit()
          .addAWTEventListener(
              event -> {
                if (event.getID() == WindowEvent.WINDOW_OPENED && !onScreen) {
                  Window window = ((WindowEvent) event).getWindow();
                  synchronized (hidden) {
                    hidden.add(window);
                  }
                  window.setVisible(false);
                }
              },
              AWTEvent.WINDOW_EVENT_MASK);
      if (!onScreen) SwingUtilities.invokeLater(this::hideWindows);
    }
  }

  static DeviceApps current() {
    return current;
  }

  void attach(HomeScreen home) {
    this.home = home;
  }

  /**
   * Tells the device's other apps this one's label and its launcher activities' icons, drawn here
   * from its own resources as PNGs, once the bus is joined.
   */
  void announce() {
    // Another of the app's processes (android:process) is not an app of its own on the home screen.
    if (!DeviceBus.enabled() || !AppProcesses.isMain()) return;
    android.content.pm.PackageManager pm = app.getPackageManager();
    CharSequence label = app.getApplicationInfo().loadLabel(pm);
    JSONObject drawn = new JSONObject();
    // The label resources a launcher reads through PackageManager: the app's and its activities'.
    JSONObject texts = new JSONObject();
    try {
      int appLabel = app.getApplicationInfo().labelRes;
      if (appLabel != 0) texts.put(Integer.toString(appLabel), String.valueOf(label));
      Intent launcher =
          new Intent(Intent.ACTION_MAIN)
              .addCategory(Intent.CATEGORY_LAUNCHER)
              .setPackage(app.getPackageName());
      for (ResolveInfo info : pm.queryIntentActivities(launcher, 0)) {
        int labelRes = info.activityInfo.labelRes;
        if (labelRes != 0) {
          texts.put(Integer.toString(labelRes), String.valueOf(info.activityInfo.loadLabel(pm)));
        }
        String png = png(info.loadIcon(pm));
        if (png != null) drawn.put(info.activityInfo.name, png);
      }
      // Its credential providers' labels, which the system's Credential Manager sheets show in
      // every other app (CredentialProviders.label).
      Intent provider =
          new Intent(CredentialProviders.SERVICE_INTERFACE).setPackage(app.getPackageName());
      for (ResolveInfo info : pm.queryIntentServices(provider, 0)) {
        int labelRes = info.serviceInfo.labelRes;
        if (labelRes != 0) {
          texts.put(Integer.toString(labelRes), String.valueOf(info.serviceInfo.loadLabel(pm)));
        }
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    DeviceBus.broadcast(
        LABEL,
        new Protocol.Json()
            .put("label", String.valueOf(label))
            .put("icons", drawn)
            .put("texts", texts)
            .object());
  }

  /** The size another app's icon is drawn at: the largest a launcher shows (48dp at xxxhdpi). */
  private static final int ICON_PX = 192;

  /**
   * [icon] drawn at {@link #ICON_PX} as a base64 PNG, or null when it cannot be. It is laid out at
   * its own size and scaled, so insets and strokes given in dp keep their proportions.
   */
  private static String png(android.graphics.drawable.Drawable icon) {
    try {
      android.graphics.Bitmap bitmap =
          android.graphics.Bitmap.createBitmap(
              ICON_PX, ICON_PX, android.graphics.Bitmap.Config.ARGB_8888);
      int width = icon.getIntrinsicWidth() > 0 ? icon.getIntrinsicWidth() : ICON_PX;
      int height = icon.getIntrinsicHeight() > 0 ? icon.getIntrinsicHeight() : ICON_PX;
      android.graphics.Canvas canvas = new android.graphics.Canvas(bitmap);
      canvas.scale((float) ICON_PX / width, (float) ICON_PX / height);
      icon.setBounds(0, 0, width, height);
      icon.draw(canvas);
      java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
      bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
      return java.util.Base64.getEncoder().encodeToString(out.toByteArray());
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** Another app's launcher icons, by package then activity class, as PNG bytes. */
  private static final Map<String, Map<String, byte[]>> icons = new ConcurrentHashMap<>();

  /**
   * [activity]'s icon as its app drew it, for this app's home screen; null until that app has told
   * it.
   */
  static android.graphics.drawable.Drawable iconOf(
      android.content.res.Resources res, ComponentName activity) {
    Map<String, byte[]> drawn = icons.get(activity.getPackageName());
    byte[] png = drawn == null ? null : drawn.get(activity.getClassName());
    if (png == null) return null;
    android.graphics.Bitmap bitmap = android.graphics.BitmapFactory.decodeByteArray(png, 0, png.length);
    return bitmap == null ? null : new android.graphics.drawable.BitmapDrawable(res, bitmap);
  }

  /** The label another app of the device told, or null. */
  static String labelOf(String packageName) {
    return labels.get(packageName);
  }

  /** {@code --apps}'s index: what the device's apps told when they last ran ({@link #preloadIndex}). */
  static final String INDEX_PROPERTY = "composeai.simulator.device.index";

  /** Apps whose label and icons came from the index: each tells its own when it runs. */
  private static final Set<String> preloaded = ConcurrentHashMap.newKeySet();

  /**
   * The labels, launcher icons and label resources each of the device's other apps told when it
   * last ran, from {@code --apps}'s index: a launcher (this app's {@link HomeScreen}, or a launcher
   * app's {@code PackageManager} and {@code LauncherApps}) shows them before the app has started.
   */
  private void preloadIndex() {
    String path = System.getProperty(INDEX_PROPERTY);
    if (path == null || path.isEmpty()) return;
    java.io.File index = new java.io.File(path);
    JSONObject root;
    try {
      root = new JSONObject(new String(java.nio.file.Files.readAllBytes(index.toPath())));
    } catch (java.io.IOException | JSONException e) {
      System.err.println("device: cannot read the app index " + index + ": " + e);
      return;
    }
    org.json.JSONArray apps = root.optJSONArray("apps");
    if (apps == null) return;
    java.io.File base = index.getParentFile();
    for (int i = 0; i < apps.length(); i++) {
      JSONObject entry = apps.optJSONObject(i);
      if (entry == null) continue;
      String pkg = entry.optString("package");
      if (pkg.isEmpty() || pkg.equals(app.getPackageName()) || !DevicePeers.isPeer(pkg)) continue;
      JSONObject texts = entry.optJSONObject("texts");
      if (texts != null) {
        for (java.util.Iterator<String> it = texts.keys(); it.hasNext(); ) {
          String id = it.next();
          try {
            DevicePeers.putText(pkg, Integer.parseInt(id), texts.optString(id));
          } catch (NumberFormatException e) {
            // Not a resource id: left out.
          }
        }
      }
      Map<String, byte[]> drawn = new java.util.HashMap<>();
      JSONObject files = entry.optJSONObject("icons");
      if (files != null) {
        for (java.util.Iterator<String> it = files.keys(); it.hasNext(); ) {
          String activity = it.next();
          try {
            drawn.put(
                activity,
                java.nio.file.Files.readAllBytes(
                    new java.io.File(base, files.optString(activity)).toPath()));
          } catch (java.io.IOException e) {
            // A missing icon: the default one shows until the app runs.
          }
        }
      }
      String label = entry.isNull("label") ? null : entry.optString("label", null);
      if (label == null && drawn.isEmpty()) continue;
      if (label != null) labels.put(pkg, label);
      icons.put(pkg, drawn);
      preloaded.add(pkg);
      registerIcons(pkg, drawn);
    }
  }

  private void heardLabel(String from, JSONObject body) {
    String label = body.isNull("label") ? null : body.optString("label");
    if (label == null) return;
    boolean known =
        label.equals(labels.put(from, label)) && icons.containsKey(from) && !preloaded.remove(from);
    Map<String, byte[]> drawn = new java.util.HashMap<>();
    JSONObject sent = body.optJSONObject("icons");
    if (sent != null) {
      for (java.util.Iterator<String> it = sent.keys(); it.hasNext(); ) {
        String name = it.next();
        drawn.put(name, java.util.Base64.getDecoder().decode(sent.optString(name)));
      }
    }
    icons.put(from, drawn);
    JSONObject texts = body.optJSONObject("texts");
    if (texts != null) {
      for (java.util.Iterator<String> it = texts.keys(); it.hasNext(); ) {
        String id = it.next();
        DevicePeers.putText(from, Integer.parseInt(id), texts.optString(id));
      }
    }
    registerIcons(from, drawn);
    if (known) return;
    // An app that joined after this one announced has not heard it yet.
    announce();
    if (home != null) home.relabel(from);
  }

  /**
   * Another app's launcher icons in this app's {@code PackageManager}, by component and by icon
   * resource, so {@code loadIcon}, {@code getActivityIcon} and {@code LauncherApps}' {@code
   * getIcon} draw them in a launcher as on a device; that app's resources are in its own process.
   */
  private void registerIcons(String packageName, Map<String, byte[]> drawn) {
    android.content.pm.PackageManager pm = app.getPackageManager();
    org.robolectric.shadows.ShadowPackageManager shadow = Shadow.extract(pm);
    for (Map.Entry<String, byte[]> icon : drawn.entrySet()) {
      ComponentName component = new ComponentName(packageName, icon.getKey());
      android.graphics.drawable.Drawable drawable = iconOf(app.getResources(), component);
      if (drawable == null) continue;
      shadow.addActivityIcon(component, drawable);
      try {
        android.content.pm.ActivityInfo info = pm.getActivityInfo(component, 0);
        if (info.icon != 0) shadow.addDrawableResolution(packageName, info.icon, drawable);
        android.content.pm.ApplicationInfo appInfo = info.applicationInfo;
        if (appInfo != null && appInfo.icon != 0) {
          shadow.addDrawableResolution(packageName, appInfo.icon, drawable);
          shadow.setApplicationIcon(packageName, drawable);
        }
      } catch (android.content.pm.PackageManager.NameNotFoundException e) {
        // Not in this app's view of the device: nothing to draw it for.
      }
    }
  }

  boolean onScreen() {
    return onScreen;
  }

  /** Whether [packageName] is another app of this device. */
  static boolean isOtherApp(String packageName) {
    return DeviceBus.enabled() && DevicePeers.isPeer(packageName);
  }

  /**
   * The device's screen goes to [packageName]: this app, or another of the device's, which then
   * starts [intent] (null: resumes its task, or starts its launcher activity).
   */
  JSONObject show(String packageName, Intent intent) throws JSONException {
    return show(packageName, intent, 0, null);
  }

  /**
   * As {@link #show(String, Intent)}; a [resultId] other than 0 asks for [intent]'s result, which
   * goes to [caller], the activity the other app's {@code getCallingActivity()} names.
   */
  private JSONObject show(String packageName, Intent intent, long resultId, ComponentName caller)
      throws JSONException {
    if (packageName.equals(self())) {
      leaveSplit();
      JSONObject shown = comeForward(intent, null, null, 0);
      DeviceBus.broadcast(EVENT, new Protocol.Json().put("to", packageName).object());
      return shown;
    }
    boolean sibling = AppProcesses.isSibling(packageName);
    if (!sibling) {
      checkShowable(packageName, intent);
      // The URIs the intent grants, the other app may now open (DeviceProviders).
      DeviceProviders.grantFrom(intent, packageName);
    }
    JSONObject window = windowBounds();
    JSONObject handOver =
        new Protocol.Json()
            .put("to", packageName)
            .put("intent", AndroidValues.intentOrNull(intent))
            .put("result", resultId == 0 ? null : resultId)
            .put("caller", resultId == 0 || caller == null ? null : caller.flattenToString())
            // Another of the app's processes, started into this one's task: back here after it.
            .put("returnTo", sibling && intent != null && resultId == 0 ? self() : null)
            .put("window", window)
            .object();
    if (DeviceBus.isRunning(packageName)) {
      goBackground();
      DeviceBus.broadcast(EVENT, handOver);
      return new Protocol.Json().put("package", packageName).put("onScreen", true).object();
    }
    // Installed but not running (--apps): started now, as the system starts an app's process
    // for an activity of it. This app stays on screen until the other can take it.
    protocol.event(
        "appStarting", new Protocol.Json().put("package", packageName).object());
    android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
    DeviceBus.whenRunning(packageName)
        .whenComplete(
            (answer, failure) ->
                main.post(
                    () -> {
                      if (failure != null) {
                        protocol.event(
                            "error",
                            new Protocol.Json()
                                .put("kind", "appStart")
                                .put("package", packageName)
                                .put("message", String.valueOf(failure))
                                .object());
                        return;
                      }
                      goBackground();
                      DeviceBus.broadcast(EVENT, handOver);
                    }));
    return new Protocol.Json()
        .put("package", packageName)
        .put("onScreen", false)
        .put("starting", true)
        .object();
  }

  /**
   * Starts [standIn]'s activity, another app's PendingIntent, in that app for a result, as the
   * system starts a credential provider's: that app comes on screen with the intent the
   * PendingIntent holds, [fillIn] filled in, and when its activity finishes this app comes back
   * and [done] gets the result code and data (on this app's main thread).
   */
  /** The system activity that starts a credential provider's PendingIntent. */
  static final String CREDENTIAL_SELECTOR =
      "com.android.credentialmanager/com.android.credentialmanager.CredentialSelectorActivity";

  void startPendingForResult(
      android.app.PendingIntent standIn,
      Intent fillIn,
      java.util.function.BiConsumer<Integer, Intent> done) {
    String[] parts = PendingIntentTokens.parts(standIn);
    if (parts == null) {
      done.accept(Activity.RESULT_CANCELED, null);
      return;
    }
    String owner = parts[0];
    long resultId = nextResult.getAndIncrement();
    pending.put(resultId, new Pending(done));
    try {
      JSONObject handOver =
          new Protocol.Json()
              .put("to", owner)
              .put(
                  "pendingIntent",
                  new Protocol.Json()
                      .put("id", Long.parseLong(parts[1]))
                      .put("life", parts[2])
                      .object())
              .put("fillIn", AndroidValues.intentOrNull(fillIn))
              // Credential Manager's selector starts it, so the provider's getCallingPackage()
              // is the system's com.android.credentialmanager, as on a device.
              .put("caller", CREDENTIAL_SELECTOR)
              .put("result", resultId)
              .put("window", windowBounds())
              .object();
      android.os.Handler main = new android.os.Handler(android.os.Looper.getMainLooper());
      DeviceBus.whenRunning(owner)
          .whenComplete(
              (answer, failure) ->
                  main.post(
                      () -> {
                        if (failure != null) {
                          Pending gone = pending.remove(resultId);
                          if (gone != null) done.accept(Activity.RESULT_CANCELED, null);
                          return;
                        }
                        goBackground();
                        DeviceBus.broadcast(EVENT, handOver);
                      }));
    } catch (JSONException e) {
      pending.remove(resultId);
      throw new IllegalStateException(e);
    }
  }

  /**
   * Refuses, before this app leaves the screen, to show another app that could not come forward:
   * one not on the device, or, with no [intent] to start, one with no launcher activity (a
   * service-only app).
   */
  private void checkShowable(String packageName, Intent intent) {
    if (!isOtherApp(packageName)) {
      throw new IllegalArgumentException(
          "no app " + packageName + " on this device; it has " + DevicePeers.packages());
    }
    if (intent != null) return;
    Intent launcher =
        new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(packageName);
    if (app.getPackageManager().queryIntentActivities(launcher, 0).isEmpty()) {
      throw new IllegalArgumentException(
          packageName + " has no launcher activity to show; start one of its activities instead");
    }
  }

  /** The {@code foreground} command: this app, or the {@code package} named, comes on screen. */
  JSONObject command(JSONObject c) throws JSONException {
    return show(c.optString("package", app.getPackageName()), null);
  }

  /**
   * The {@code split} command: this app and the one {@code package} names share the screen, this
   * one first; {@code "action":"off"} gives this one the whole screen again.
   */
  JSONObject splitCommand(JSONObject c) throws JSONException {
    if ("off".equals(c.optString("action"))) return show(app.getPackageName(), null);
    if (!c.has("package")) {
      throw new IllegalArgumentException(
          "split takes the package of another app of the device: " + DevicePeers.packages());
    }
    return split(c.getString("package"));
  }

  /**
   * This app takes the first half of the screen and [other] the second, starting its launcher
   * activity or resuming its task there.
   */
  JSONObject split(String other) throws JSONException {
    checkShowable(other, null);
    // Comes on screen alone first: whatever else was there goes to the background.
    if (!onScreen || side != null) show(app.getPackageName(), null);
    Configuration config = app.getResources().getConfiguration();
    int[] halves =
        DisplayGeometry.splitHalves(
            config.screenWidthDp, config.screenHeightDp, display.foldVertical());
    boolean sideBySide = halves[1] == config.screenHeightDp;
    enterSplit("first", other, halves[0], halves[1], sideBySide);
    if (home != null) {
      Navigator.Entry top = navigator.top(Display.DEFAULT_DISPLAY);
      // From the home screen's icon: this app's own task takes the first half.
      if (top == null || top.system) home.launch();
    }
    JSONObject split =
        new Protocol.Json()
            .put("side", "second")
            .put("sideBySide", sideBySide)
            .put("partner", app.getPackageName())
            .put("widthDp", halves[2])
            .put("heightDp", halves[3])
            .object();
    Runnable tell =
        () -> {
          Window main = mainWindow();
          JSONObject window = null;
          if (main != null) {
            window =
                new Protocol.Json()
                    .put("x", main.getX() + (sideBySide ? main.getWidth() : 0))
                    .put("y", main.getY() + (sideBySide ? 0 : main.getHeight()))
                    .object();
          }
          DeviceBus.broadcast(
              EVENT,
              new Protocol.Json().put("to", other).put("split", split).put("window", window).object());
        };
    // In a window: once it has shrunk to the first half, the second opens beside it.
    if (GraphicsEnvironment.isHeadless()) tell.run();
    else SwingUtilities.invokeLater(tell);
    return new Protocol.Json()
        .put("package", app.getPackageName())
        .put("split", describeSplit())
        .put("display", display.describe())
        .object();
  }

  private void heard(String from, JSONObject body) throws JSONException {
    String to = body.optString("to");
    JSONObject split = body.optJSONObject("split");
    if (to.equals(self())) {
      // A start from another of the app's processes links this task to it; a later handover (the
      // screen coming back here) keeps the link, and a start of a new task of its own drops it.
      String linkedTo = Protocol.string(body, "returnTo");
      if (linkedTo != null) {
        returnTo = linkedTo;
      } else if (body.optJSONObject("intent") != null && taskIsEmpty()) {
        returnTo = null;
      }
      Intent sent = AndroidValues.intent(body, "intent");
      JSONObject pendingIntent = body.optJSONObject("pendingIntent");
      if (pendingIntent != null) {
        // The system starts one of this app's PendingIntents for a result (a credential
        // provider's activity): the intent it holds, with the system's fill-in.
        sent =
            PendingIntentTokens.savedIntent(
                pendingIntent.getLong("id"), pendingIntent.optString("life"));
        if (sent == null) {
          sendResult(from, body.optLong("result"), Activity.RESULT_CANCELED, null);
          return;
        }
        Intent fillIn = AndroidValues.intent(body, "fillIn");
        if (fillIn != null) sent.fillIn(fillIn, 0);
      }
      if (split != null) {
        enterSplit(
            split.getString("side"),
            split.getString("partner"),
            split.getInt("widthDp"),
            split.getInt("heightDp"),
            split.optBoolean("sideBySide", true));
      } else {
        leaveSplit();
      }
      String caller = Protocol.string(body, "caller");
      comeForward(
          sent,
          body.optJSONObject("window"),
          from,
          body.optLong("result"),
          caller == null ? null : ComponentName.unflattenFromString(caller));
    } else if (split != null && app.getPackageName().equals(split.optString("partner"))) {
      // The first half: it stays as it is.
    } else if (onScreen) {
      goBackground();
    }
  }

  /**
   * HOME with a home app on the device ({@code --home}): the home app comes on screen and starts
   * its {@code HOME} activity, which a launcher declares {@code singleTask}, so it hears {@code
   * onNewIntent} as on a device. Pressed in the home app itself, that activity comes back to the
   * top of its task. A split screen ends.
   */
  JSONObject goHome() throws JSONException {
    String homePackage = DeviceHome.packageName();
    if (homePackage == null) throw new IllegalStateException("no home app on this device");
    Intent intent = DeviceHome.intent(homePackage);
    if (homePackage.equals(app.getPackageName())) {
      leaveSplit();
      JSONObject shown = comeForward(intent, null, null, 0);
      DeviceBus.broadcast(EVENT, new Protocol.Json().put("to", homePackage).object());
      return shown.put("surface", "home");
    }
    if (!isOtherApp(homePackage)) {
      throw new IllegalStateException(
          "the home app " + homePackage + " is not on this device; it has " + DevicePeers.packages());
    }
    if (app.getPackageManager().queryIntentActivities(intent, 0).isEmpty()) {
      throw new IllegalStateException(homePackage + " has no MAIN/HOME activity to show");
    }
    return show(homePackage, intent).put("surface", "home");
  }

  /**
   * The app's last activity on the default display finished (Back from its root): with a home app
   * on the device, it comes on screen, as the system shows the home screen under the app's task.
   * The home app's own home screen finishing is started again, as the system restarts it.
   */
  void taskEmptied() {
    // The activity handed its result back to the app that asked for it, which comes on screen
    // itself (activityResult): the home screen does not.
    boolean resultHandedBack = handedBack;
    handedBack = false;
    if (resultHandedBack) return;
    // Started from another of the app's processes, in its task: that process comes back.
    String back = returnTo;
    returnTo = null;
    if (back != null && onScreen && side == null) {
      try {
        show(back, null);
      } catch (JSONException | RuntimeException e) {
        protocol.event(
            "error",
            new Protocol.Json().put("kind", "process").put("message", String.valueOf(e)).object());
      }
      return;
    }
    if (!DeviceHome.enabled() || !onScreen || side != null) return;
    try {
      goHome();
    } catch (JSONException | RuntimeException e) {
      protocol.event(
          "error",
          new Protocol.Json().put("kind", "home").put("message", String.valueOf(e)).object());
    }
  }

  /**
   * HOME, pressed in this app's half of a split screen: the split ends, the other app goes to the
   * background, and this one's home screen takes the whole display.
   */
  void endSplitForHome() {
    if (side == null) return;
    leaveSplit();
    DeviceBus.broadcast(EVENT, new Protocol.Json().put("to", self()).object());
    event();
  }

  /**
   * Answers the other half's screenshot requests with [screen], this app's screen as it is drawn.
   */
  void screenSource(java.util.function.Supplier<android.graphics.Bitmap> screen) {
    this.screen = screen;
    if (!DeviceBus.enabled()) return;
    DeviceBus.on(
        SCREENSHOT,
        (from, body, reply) -> {
          android.graphics.Bitmap bitmap = screen.get();
          if (bitmap == null) {
            reply.fail(BusError.illegalState("nothing on screen to capture"));
            return;
          }
          java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
          bitmap.compress(android.graphics.Bitmap.CompressFormat.PNG, 100, out);
          reply.send(
              new Protocol.Json()
                  .put("png", java.util.Base64.getEncoder().encodeToString(out.toByteArray()))
                  .object());
        });
  }

  /**
   * The whole screen, for a screenshot: [own] alone, or, on a split screen, [own] and the other
   * app's half, which it draws, in their places, side by side or one above the other.
   */
  android.graphics.Bitmap wholeScreen(android.graphics.Bitmap own) {
    if (side == null || partner == null) return own;
    JSONObject answer;
    try {
      answer = DeviceBus.request(partner, SCREENSHOT, new JSONObject()).get(10, TimeUnit.SECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(e);
    } catch (ExecutionException e) {
      throw new IllegalStateException(
          partner + " did not draw its half of the screen: " + BusError.of(e).getMessage(), e);
    } catch (TimeoutException e) {
      throw new IllegalStateException(partner + " did not draw its half of the screen", e);
    }
    String png = Protocol.string(answer, "png");
    if (png == null) throw new IllegalStateException(partner + " drew no half of the screen");
    byte[] bytes = java.util.Base64.getDecoder().decode(png);
    android.graphics.Bitmap other =
        android.graphics.BitmapFactory.decodeByteArray(bytes, 0, bytes.length);
    android.graphics.Bitmap first = "first".equals(side) ? own : other;
    android.graphics.Bitmap second = "first".equals(side) ? other : own;
    int width =
        sideBySide ? first.getWidth() + second.getWidth() : Math.max(first.getWidth(), second.getWidth());
    int height =
        sideBySide
            ? Math.max(first.getHeight(), second.getHeight())
            : first.getHeight() + second.getHeight();
    android.graphics.Bitmap whole =
        android.graphics.Bitmap.createBitmap(width, height, android.graphics.Bitmap.Config.ARGB_8888);
    android.graphics.Canvas canvas = new android.graphics.Canvas(whole);
    canvas.drawColor(android.graphics.Color.BLACK);
    canvas.drawBitmap(first, 0, 0, null);
    canvas.drawBitmap(
        second, sideBySide ? first.getWidth() : 0, sideBySide ? 0 : first.getHeight(), null);
    return whole;
  }

  /** Where this app is on a split screen, or null. */
  JSONObject describeSplit() {
    if (side == null) return null;
    return new Protocol.Json().put("side", side).put("with", partner).object();
  }

  private void enterSplit(
      String side, String partner, int widthDp, int heightDp, boolean sideBySide) {
    if (this.side == null) whole = display.save();
    this.side = side;
    this.partner = partner;
    this.sideBySide = sideBySide;
    boolean was = multiWindow;
    multiWindow = true;
    markMultiWindow();
    display.splitTo(widthDp, heightDp);
    displayChangedUnderTop();
    if (!was) multiWindowChanged();
  }

  /** The split ends for this app: the whole display again, out of multi-window mode. */
  private void leaveSplit() {
    if (side == null) return;
    side = null;
    partner = null;
    multiWindow = false;
    markMultiWindow();
    display.restore(whole);
    displayChangedUnderTop();
    whole = null;
    multiWindowChanged();
  }

  private static boolean onDefaultDisplay(Activity activity) {
    try {
      Display d = activity.getDisplay();
      return d == null || d.getDisplayId() == Display.DEFAULT_DISPLAY;
    } catch (UnsupportedOperationException e) {
      return true;
    }
  }

  /**
   * The activities under the top one hear of the display's new size too, the home screen and a
   * stopped task included: the display change went to the top activity only.
   */
  private void displayChangedUnderTop() {
    navigator.displayChanged(Display.DEFAULT_DISPLAY);
  }

  private void markMultiWindow() {
    for (Navigator.Entry entry : navigator.backStack()) {
      if (entry.system || entry.displayId != Display.DEFAULT_DISPLAY) continue;
      ShadowActivity shadow = Shadow.extract(entry.activity());
      shadow.setInMultiWindowMode(multiWindow);
    }
  }

  /** {@code onMultiWindowModeChanged}, as the system calls it on each of the app's activities. */
  private void multiWindowChanged() {
    Configuration config = app.getResources().getConfiguration();
    for (Navigator.Entry entry : navigator.backStack()) {
      if (entry.system || entry.displayId != Display.DEFAULT_DISPLAY) continue;
      Activity activity = entry.activity();
      if (activity.isFinishing() || activity.isDestroyed()) continue;
      activity.onMultiWindowModeChanged(multiWindow, new Configuration(config));
    }
  }

  /** The system-UI step for an activity of another of the device's apps: that app starts it. */
  private boolean handle(Intent intent, int requestCode, Activity requester) {
    if (Intent.ACTION_CHOOSER.equals(intent.getAction()) || !DeviceBus.enabled()) return false;
    String target = otherAppFor(intent);
    if (target == null) return false;
    long resultId = 0;
    if (requester != null && requestCode >= 0) {
      // Its result comes back when the other app's activity finishes (activityResult).
      resultId = nextResult.getAndIncrement();
      pending.put(
          resultId, new Pending(requester, navigator.requestOf(requester), requestCode));
    }
    try {
      show(target, intent, resultId, requester == null ? null : requester.getComponentName());
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return true;
  }

  /**
   * An activity this app started in another for a result has finished: the result goes to the
   * requester, which comes back on screen, as the caller's task does when the activity started into
   * it finishes, unless the two apps share a split screen.
   */
  private void activityResult(String from, JSONObject body) throws JSONException {
    Pending request = pending.remove(body.optLong("id"));
    if (request == null) return;
    int resultCode = body.optInt("resultCode", Activity.RESULT_CANCELED);
    Intent data = AndroidValues.intent(body, "data");
    if (request.callback != null) {
      // The system's own request: this app comes back on screen, and the system has the result.
      // It went to the background to start it, so it comes back even when the other app never
      // came on screen (its PendingIntent was cancelled).
      boolean splitWith = side != null && from.equals(partner);
      if (!onScreen && !splitWith) {
        comeForward(null, body.optJSONObject("window"), null, 0);
        DeviceBus.broadcast(EVENT, new Protocol.Json().put("to", self()).object());
      }
      request.callback.accept(resultCode, data);
      return;
    }
    // The requester, or the instance that replaced it when it was re-created meanwhile.
    Activity requester =
        navigator.isRunning(request.requester)
            ? request.requester
            : navigator.runningFor(request.request);
    boolean running = requester != null;
    if (running) navigator.deliverResult(requester, request.requestCode, resultCode, data);
    protocol.event(
        "activityResult",
        new Protocol.Json()
            .put("from", from)
            .put("requestCode", request.requestCode)
            .put("resultCode", resultCode)
            .put("data", data == null ? null : Intents.toJson(data))
            .put("delivered", running)
            .object());
    boolean splitWith = side != null && from.equals(partner);
    if (body.optBoolean("onScreen") && !onScreen && !splitWith) {
      comeForward(null, body.optJSONObject("window"), null, 0);
      DeviceBus.broadcast(EVENT, new Protocol.Json().put("to", self()).object());
    }
  }

  /** Sends [resultCode] and [data] to [to]'s request [id], once this app's activity finishes. */
  /**
   * Whether this app's activity just sent its result to the app that started it for one: that app
   * comes forward, so the task emptying is not a return to the home screen ({@link
   * #taskEmptied}).
   */
  private boolean handedBack;

  private void sendResult(String to, long id, int resultCode, Intent data) {
    if (onScreen) handedBack = true;
    JSONObject window;
    try {
      window = windowBounds();
    } catch (JSONException e) {
      window = null;
    }
    // The URIs the result grants, the app that asked for it may now open (DeviceProviders).
    DeviceProviders.grantFrom(data, to);
    DeviceBus.request(
        to,
        RESULT,
        new Protocol.Json()
            .put("id", id)
            .put("resultCode", resultCode)
            .put("data", AndroidValues.intentOrNull(data))
            .put("onScreen", onScreen)
            .put("window", window)
            .object());
  }

  /**
   * Starts [intent] in the other app of the device whose activity it names or only it handles,
   * which comes on screen; null, and nothing done, when the intent is this app's.
   */
  JSONObject startInOtherApp(Intent intent) throws JSONException {
    if (!DeviceBus.enabled()) return null;
    String target = otherAppFor(intent);
    return target == null ? null : show(target, intent);
  }

  /** The other app of the device [intent] starts an activity of, or null when it is this one's. */
  private String otherAppFor(Intent intent) {
    String process = otherProcessFor(intent);
    if (process != null) return process;
    if (intent.getComponent() != null) {
      String pkg = intent.getComponent().getPackageName();
      return isOtherApp(pkg) ? pkg : null;
    }
    if (intent.getPackage() != null) {
      return isOtherApp(intent.getPackage()) ? intent.getPackage() : null;
    }
    String other = null;
    for (ResolveInfo info : app.getPackageManager().queryIntentActivities(intent, 0)) {
      String pkg = info.activityInfo.packageName;
      // One of the app's own handles it: it stays here, as the app's own handler would win a
      // chooser the user has set no default for.
      if (pkg.equals(app.getPackageName())) return null;
      if (other == null && isOtherApp(pkg)) other = pkg;
    }
    return other;
  }

  /**
   * The bus address of another of this app's processes, where the activity [intent] starts is
   * declared to run ({@code android:process}); null when it runs here, or is not this app's.
   */
  private String otherProcessFor(Intent intent) {
    if (!AppProcesses.multi()) return null;
    ResolveInfo info = app.getPackageManager().resolveActivity(intent, 0);
    if (info == null || info.activityInfo == null) return null;
    if (!app.getPackageName().equals(info.activityInfo.packageName)) return null;
    return AppProcesses.elsewhere(info.activityInfo);
  }

  /** Whether this process has no activity of the app's on the default display. */
  private boolean taskIsEmpty() {
    Navigator.Entry top = navigator.top(Display.DEFAULT_DISPLAY);
    return top == null || top.system;
  }

  /** This simulator's bus address: the package, or one of the app's other processes. */
  private static String self() {
    return AppProcesses.busAddress();
  }

  /**
   * This app comes on screen, starting [intent] if there is one; a [resultId] other than 0 sends
   * that activity's result back to [resultFrom] when it finishes.
   */
  private JSONObject comeForward(Intent intent, JSONObject window, String resultFrom, long resultId)
      throws JSONException {
    return comeForward(intent, window, resultFrom, resultId, null);
  }

  /** As above; [caller] is the activity of [resultFrom] that asked for the result. */
  private JSONObject comeForward(
      Intent intent, JSONObject window, String resultFrom, long resultId, ComponentName caller)
      throws JSONException {
    onScreen = true;
    AppFocus.set(true);
    showWindows(window);
    JSONObject result;
    if (intent != null) {
      Intent start = new Intent(intent);
      // A start for a result goes into the caller's task, as on a device; otherwise a new task.
      if (resultId == 0) start.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
      if (start.getComponent() == null) start.setPackage(app.getPackageName());
      try {
        result = navigator.startActivity(start, -1, null, null, resultId == 0 ? null : caller);
      } catch (RuntimeException e) {
        // It never started, so the caller waiting for its result gets RESULT_CANCELED.
        if (resultId != 0) sendResult(resultFrom, resultId, Activity.RESULT_CANCELED, null);
        throw e;
      }
      Navigator.Entry started = navigator.top(Display.DEFAULT_DISPLAY);
      if (resultId != 0 && started != null && !started.system) {
        started.resultTo = (code, data) -> sendResult(resultFrom, resultId, code, data);
      }
    } else if (home != null) {
      result = home.launch();
    } else {
      result = navigator.bringAppForward();
      if (result == null && DeviceHome.isHome(app)) {
        // The home app's task is its home screen, which may have no launcher icon of its own.
        result = navigator.startActivity(DeviceHome.intent(app.getPackageName()), -1);
      }
      if (result == null) {
        Intent launcher = app.getPackageManager().getLaunchIntentForPackage(app.getPackageName());
        if (launcher == null) throw new IllegalStateException("the app has no launcher activity");
        result = navigator.startActivity(launcher.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK), -1);
      }
    }
    // Even when it was on screen already: the device's name follows the last app to come forward.
    event();
    return new Protocol.Json()
        .put("package", app.getPackageName())
        .put("onScreen", true)
        .put("activity", result)
        .object();
  }

  private void goBackground() {
    // The app its result went to is on screen now: a later empty task goes home again.
    handedBack = false;
    if (!onScreen) return;
    leaveSplit();
    onScreen = false;
    AppFocus.set(false);
    if (home != null) {
      Navigator.Entry top = navigator.top(Display.DEFAULT_DISPLAY);
      if (top != null && !top.system) home.goHome();
    } else {
      navigator.coveredByAnotherApp();
    }
    SwingUtilities.invokeLater(this::hideWindows);
    event();
  }

  private void event() {
    protocol.event(
        EVENT,
        new Protocol.Json()
            .put("package", app.getPackageName())
            .put("onScreen", onScreen)
            .put("split", side)
            .object());
  }

  // ---------------------------------------------------------------------------------------------
  // Windows

  /** Where the main window is, for the app coming forward to open its own; null headless. */
  private static JSONObject windowBounds() throws JSONException {
    Window main = mainWindow();
    if (main == null) return null;
    return new Protocol.Json().put("x", main.getX()).put("y", main.getY()).object();
  }

  private static Window mainWindow() {
    if (GraphicsEnvironment.isHeadless()) return null;
    JPanel panel = SimulatorPanelRegistry.getActivePanel();
    return panel == null ? null : SwingUtilities.getWindowAncestor(panel);
  }

  private void hideWindows() {
    if (onScreen || GraphicsEnvironment.isHeadless()) return;
    for (Window window : Window.getWindows()) {
      if (!window.isShowing()) continue;
      synchronized (hidden) {
        hidden.add(window);
      }
      window.setVisible(false);
    }
  }

  private void showWindows(JSONObject at) {
    if (GraphicsEnvironment.isHeadless()) return;
    int x = at == null ? Integer.MIN_VALUE : at.optInt("x", Integer.MIN_VALUE);
    int y = at == null ? Integer.MIN_VALUE : at.optInt("y", Integer.MIN_VALUE);
    SwingUtilities.invokeLater(
        () -> {
          List<Window> windows;
          synchronized (hidden) {
            windows = new ArrayList<>(hidden);
            hidden.clear();
          }
          Window main = mainWindow();
          if (main != null && x != Integer.MIN_VALUE && y != Integer.MIN_VALUE) {
            main.setLocation(x, y);
          }
          for (Window window : windows) if (window.isDisplayable()) window.setVisible(true);
          if (main != null) main.toFront();
        });
  }

  /** The launcher activity of another of the device's apps, for its home-screen icon. */
  static Intent launcherOf(ComponentName activity) {
    return new Intent(Intent.ACTION_MAIN)
        .addCategory(Intent.CATEGORY_LAUNCHER)
        .setComponent(activity)
        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK | Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
  }
}
