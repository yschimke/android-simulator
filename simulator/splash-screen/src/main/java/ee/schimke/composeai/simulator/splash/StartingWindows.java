package ee.schimke.composeai.simulator.splash;

import android.app.Activity;
import android.app.Application;
import android.content.Intent;
import android.content.res.Configuration;
import android.graphics.PixelFormat;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewTreeObserver;
import android.view.WindowManager;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The starting windows of an app's launches: a splash window put over a launched activity before
 * its {@code onCreate}, as the system adds one before the app's process has drawn anything, and
 * taken away when the activity's window first draws. An app that holds its first frame (a
 * pre-draw listener returning false, as {@code SplashScreen.setKeepOnScreenCondition} does on API
 * 31+) keeps the splash up until it lets the frame through.
 *
 * <p>The window is {@code TYPE_APPLICATION_STARTING}, so it sits over the activity's own window,
 * takes no touches and no focus, and is left out of the accessibility tree; the simulator's
 * screenshots, recordings and stillness waits see it as they see any window. A launch activity
 * that finishes before it draws (a trampoline) hands its splash to the next activity the app
 * starts, as the system transfers a starting window within a task.
 */
final class StartingWindows implements Application.ActivityLifecycleCallbacks {
  /**
   * The most a splash stays up. A device keeps it until the app draws, however long; this bound
   * only keeps a launch whose first frame the simulator never sees from showing a splash forever.
   */
  static final long MAX_SHOWN_MS = 10_000L;

  /** How long a finished trampoline's splash waits for the activity it starts. */
  static final long TRANSFER_WINDOW_MS = 1_000L;

  private final Handler main = new Handler(Looper.getMainLooper());
  private PluginSessionContext session;
  private int alive;
  private boolean configurationChange;
  private Shown shown;
  private SplashLook pendingLook;
  private int pendingDisplay;
  private long pendingUntil;
  private int count;
  private JSONObject last;
  private Activity resumed;

  /** Each live activity's splash as its manifest theme drew it, for {@code op: show}. */
  private final java.util.Map<Activity, SplashLook> looks = new java.util.WeakHashMap<>();

  private final class Shown {
    final Activity owner;
    final SplashView view;
    final long since;
    boolean held;
    View watched;
    ViewTreeObserver.OnDrawListener onDraw;

    Shown(Activity owner, SplashView view, long since) {
      this.owner = owner;
      this.view = view;
      this.since = since;
    }
  }

  /** Registered on [app] for the session. */
  static StartingWindows install(Application app) {
    StartingWindows windows = new StartingWindows();
    app.registerActivityLifecycleCallbacks(windows);
    return windows;
  }

  /** {@link #command} on the main thread, from whichever thread the command arrived on. */
  JSONObject commandOnMain(JSONObject payload) throws Exception {
    if (Looper.myLooper() == Looper.getMainLooper()) return command(payload);
    java.util.concurrent.FutureTask<JSONObject> task =
        new java.util.concurrent.FutureTask<>(() -> command(payload));
    main.post(task);
    return task.get();
  }

  void setSession(PluginSessionContext session) {
    this.session = session;
  }

  @Override
  public void onActivityPreCreated(Activity activity, Bundle savedInstanceState) {
    if (!isApp(activity) || !isPhone(activity)) return;
    boolean noneAlive = alive == 0;
    boolean recreated = configurationChange;
    configurationChange = false;
    alive++;
    int display = displayOf(activity);
    SplashLook look;
    if (shown != null && shown.owner != activity && displayOf(shown.owner) == display) {
      // Started on its display before the launch activity drew: the starting window moves to it.
      look = shown.view.look();
      hide("transferred");
    } else if (pendingLook != null
        && pendingDisplay == display
        && SystemClock.uptimeMillis() <= pendingUntil) {
      look = pendingLook;
    } else {
      Intent intent = activity.getIntent();
      boolean launcher =
          intent != null
              && Intent.ACTION_MAIN.equals(intent.getAction())
              && intent.hasCategory(Intent.CATEGORY_LAUNCHER);
      try {
        look = SplashLook.of(activity);
      } catch (RuntimeException e) {
        return;
      }
      looks.put(activity, look);
      if (!SplashSpec.shows(
          recreated, launcher, noneAlive, look.translucent, look.noDisplay)) {
        return;
      }
      // One splash at a time: another display's stays up until its own activity draws.
      if (shown != null) return;
    }
    pendingLook = null;
    show(activity, look);
  }

  @Override
  public void onActivityPostCreated(Activity activity, Bundle savedInstanceState) {
    if (shown == null || shown.owner != activity || shown.watched != null) return;
    // The decor exists by now for any activity that set content; resuming would create it anyway.
    View decor = activity.getWindow().getDecorView();
    Shown current = shown;
    current.watched = decor;
    if (decor.isAttachedToWindow()) {
      watch(current, decor);
    } else {
      decor.addOnAttachStateChangeListener(
          new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
              v.removeOnAttachStateChangeListener(this);
              if (shown == current) watch(current, v);
            }

            @Override
            public void onViewDetachedFromWindow(View v) {}
          });
    }
  }

  /** Takes the splash away once [decor]'s window draws: a draw no pre-draw listener held back. */
  private void watch(Shown current, View decor) {
    ViewTreeObserver observer = decor.getViewTreeObserver();
    current.onDraw =
        () ->
            main.post(
                () -> {
                  if (shown == current) hide("drawn");
                });
    observer.addOnDrawListener(current.onDraw);
  }

  @Override
  public void onActivityDestroyed(Activity activity) {
    if (!isApp(activity) || !isPhone(activity)) return;
    alive = Math.max(0, alive - 1);
    if (activity.isChangingConfigurations()) configurationChange = true;
    if (shown == null || shown.owner != activity) return;
    if (activity.isFinishing() && !activity.isChangingConfigurations()) {
      // A trampoline: the next activity it started takes the splash on.
      pendingLook = shown.view.look();
      pendingDisplay = displayOf(activity);
      pendingUntil = SystemClock.uptimeMillis() + TRANSFER_WINDOW_MS;
    }
    hide("destroyed");
  }

  /** Called every main-loop cycle. */
  void onCycle() {
    if (shown != null && !shown.held && SystemClock.uptimeMillis() - shown.since > MAX_SHOWN_MS) {
      hide("timeout");
    }
    if (pendingLook != null && SystemClock.uptimeMillis() > pendingUntil) pendingLook = null;
  }

  /**
   * The {@code splash} command: no {@code op} (or {@code state}) describes the splash; {@code
   * show} puts the resumed activity's splash up and holds it, so it can be looked at, until {@code
   * hide}. On the main thread.
   */
  JSONObject command(JSONObject payload) {
    String op = payload.optString("op", "state");
    switch (op) {
      case "state":
        break;
      case "show":
        if (resumed == null) throw new IllegalStateException("no app activity is resumed");
        hide("replaced");
        SplashLook look = looks.get(resumed);
        if (look == null) look = SplashLook.of(resumed);
        show(resumed, look);
        if (shown != null) shown.held = true;
        break;
      case "hide":
        hide("command");
        break;
      default:
        throw new IllegalArgumentException("splash op is state, show or hide, not " + op);
    }
    return describe();
  }

  JSONObject describe() {
    JSONObject json = new JSONObject();
    try {
      json.put("showing", shown != null);
      if (shown != null && shown.held) json.put("held", true);
      json.put("shown", count);
      if (shown != null) {
        json.put("activity", shown.owner.getComponentName().flattenToShortString());
        json.put("ms", SystemClock.uptimeMillis() - shown.since);
        json.put("look", shown.view.look().describe());
      }
      if (last != null) json.put("last", last);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return json;
  }

  private void show(Activity activity, SplashLook look) {
    SplashView view = new SplashView(activity, look);
    WindowManager.LayoutParams params =
        new WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_STARTING,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                | WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
                | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
            PixelFormat.OPAQUE);
    params.setTitle("Splash Screen " + activity.getPackageName());
    params.layoutInDisplayCutoutMode =
        WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
    params.setFitInsetsTypes(0);
    params.windowAnimations = 0;
    try {
      activity.getWindowManager().addView(view, params);
    } catch (RuntimeException e) {
      return;
    }
    shown = new Shown(activity, view, SystemClock.uptimeMillis());
    count++;
    emit("shown", activity, null);
  }

  private void hide(String reason) {
    Shown current = shown;
    if (current == null) return;
    shown = null;
    if (current.watched != null && current.onDraw != null) {
      ViewTreeObserver observer = current.watched.getViewTreeObserver();
      if (observer.isAlive()) observer.removeOnDrawListener(current.onDraw);
    }
    try {
      current.owner.getWindowManager().removeViewImmediate(current.view);
    } catch (RuntimeException e) {
      // Already gone with its activity's windows.
    }
    long ms = SystemClock.uptimeMillis() - current.since;
    last = new JSONObject();
    try {
      last.put("activity", current.owner.getComponentName().flattenToShortString());
      last.put("ms", ms);
      last.put("reason", reason);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    emit("hidden", current.owner, last);
  }

  private void emit(String state, Activity activity, JSONObject extra) {
    if (session == null) return;
    try {
      JSONObject body = extra != null ? new JSONObject(extra.toString()) : new JSONObject();
      body.put("state", state);
      body.put("activity", activity.getComponentName().flattenToShortString());
      session.emitEvent("splash", body);
    } catch (JSONException | RuntimeException e) {
      // Events are best effort.
    }
  }

  /** The app's own activities, not the simulator's home screen, lock screen or system UI. */
  private static boolean isApp(Activity activity) {
    String name = activity.getClass().getName();
    return !name.startsWith("ee.schimke.composeai.simulator.") && !name.startsWith("org.robolectric.");
  }

  /**
   * The display [activity] is on: a starting window moves only within its display's task, so an
   * activity started on another ({@code ActivityOptions.setLaunchDisplayId}) leaves it in place.
   */
  private static int displayOf(Activity activity) {
    try {
      android.view.Display display = activity.getDisplay();
      if (display != null) return display.getDisplayId();
    } catch (RuntimeException e) {
      // Not attached to a display yet: the default one.
    }
    return android.view.Display.DEFAULT_DISPLAY;
  }

  /** Phones, tablets and foldables: watches, cars and TVs have no Android 12 splash screen. */
  private static boolean isPhone(Activity activity) {
    int type = activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_TYPE_MASK;
    return type != Configuration.UI_MODE_TYPE_WATCH
        && type != Configuration.UI_MODE_TYPE_CAR
        && type != Configuration.UI_MODE_TYPE_TELEVISION;
  }

  @Override
  public void onActivityCreated(Activity activity, Bundle savedInstanceState) {}

  @Override
  public void onActivityStarted(Activity activity) {}

  @Override
  public void onActivityResumed(Activity activity) {
    if (isApp(activity)) resumed = activity;
  }

  @Override
  public void onActivityPaused(Activity activity) {
    if (resumed == activity) resumed = null;
  }

  @Override
  public void onActivityStopped(Activity activity) {}

  @Override
  public void onActivitySaveInstanceState(Activity activity, Bundle outState) {}
}
