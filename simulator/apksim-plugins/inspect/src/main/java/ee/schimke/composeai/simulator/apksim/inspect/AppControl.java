package ee.schimke.composeai.simulator.apksim.inspect;

import android.app.Activity;
import android.app.Application;
import android.app.Instrumentation;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.ComponentInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Parcel;
import android.os.PowerManager;
import android.util.Base64;
import android.util.SparseArray;
import java.lang.ref.WeakReference;
import java.lang.reflect.Array;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Collection;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What a control client does to the running app that apksim has no command for: the {@code app-control} command. Each
 * answer is a JSON object.
 */
final class AppControl {
  static final String COMMAND = "app-control";
  private static final String USAGE =
      "usage: app-control finish | state | restore FILE|none | components | stop-service COMPONENT|ACTION | screen [on|off]";
  private static final int MAX_JSON_DEPTH = 32;
  private static final int MAX_TEXT = 200;

  /** The activity that was in front last; it stays so behind the home screen. */
  private static WeakReference<Activity> front = new WeakReference<>(null);

  /** The state the front activity is to be made again with, by {@code restore}; null for none. */
  private static Bundle restoring;

  private static String restoringOf;

  private AppControl() {}

  static void install(Application app) {
    app.registerActivityLifecycleCallbacks(new Front());
  }

  static String command(String[] a, Application app) throws Exception {
    if (a.length == 2) {
      switch (a[1]) {
        case "finish":
          Activity finished = top();
          finished.finish();
          return new JSONObject().put("finished", finished.getClass().getName()).toString();
        case "state":
          return state(app).toString();
        case "components":
          return components(app).toString();
        case "screen":
          return screen(app).toString();
        default:
          return USAGE;
      }
    }
    if (a.length == 3 && a[1].equals("restore")) return restore(app, Leaks.plain(a[2])).toString();
    if (a.length == 3 && a[1].equals("stop-service")) return stopService(app, Leaks.plain(a[2])).toString();
    if (a.length == 3 && a[1].equals("screen") && (a[2].equals("on") || a[2].equals("off"))) {
      turnScreen(app, a[2].equals("on"));
      return screen(app).toString();
    }
    return USAGE;
  }

  private static Activity top() {
    Activity a = front.get();
    if (a == null || a.isDestroyed() || a.isFinishing()) throw new IllegalStateException("no activity is running");
    return a;
  }

  /**
   * The front activity's instance state, as the system would keep it. Only of one that is stopped: AndroidX takes the
   * saving itself as the activity's leaving, and one in front would go on with its lifecycle out of step.
   */
  private static JSONObject state(Application app) throws JSONException {
    Activity a = top();
    if (Front.started == a) throw new IllegalStateException("the activity is on screen: `home` first, `resume` after");
    Bundle state = new Bundle();
    new Instrumentation().callActivityOnSaveInstanceState(a, state);
    // Through a parcel and back, as a re-created activity receives it: what cannot make that trip fails here too.
    Parcel parcel = Parcel.obtain();
    try {
      parcel.writeBundle(state);
      byte[] bytes = parcel.marshall();
      parcel.setDataPosition(0);
      Bundle read = parcel.readBundle(app.getClassLoader());
      return new JSONObject().put("activity", a.getClass().getName()).put("bytes", bytes.length)
          .put("savedState", Base64.encodeToString(bytes, Base64.NO_WRAP)).put("bundle", json(read, 0));
    } finally {
      parcel.recycle();
    }
  }

  /**
   * The state in {@code file}, as {@code state} gave it in base64, for the front activity's next instance: apksim's
   * {@code process-death}, right after this, makes every activity again from a state of its own, and that one is given
   * this instead. {@code none} takes it back.
   */
  private static JSONObject restore(Application app, String file) throws Exception {
    restoring = null;
    if (file.equals("none")) return new JSONObject().put("restoring", JSONObject.NULL);
    byte[] bytes = Base64.decode(Files.readAllBytes(Path.of(file)), Base64.DEFAULT);
    Parcel parcel = Parcel.obtain();
    try {
      parcel.unmarshall(bytes, 0, bytes.length);
      parcel.setDataPosition(0);
      Bundle state = parcel.readBundle(app.getClassLoader());
      if (state == null) throw new IllegalArgumentException("not an activity's state: " + file);
      // Read now, so that what cannot be is this command's failure and not the activity's.
      state.keySet();
      restoringOf = top().getClass().getName();
      restoring = state;
      return new JSONObject().put("restoring", restoringOf);
    } finally {
      parcel.recycle();
    }
  }

  private static JSONObject json(Bundle state, int depth) throws JSONException {
    JSONObject json = new JSONObject();
    if (depth >= MAX_JSON_DEPTH) return json.put("_truncated", "max depth reached");
    for (String key : state.keySet()) json.put(key, value(state.get(key), depth + 1));
    return json;
  }

  /** Numbers, strings and booleans as themselves, bundles and lists nested, anything else as its class and text. */
  private static Object value(Object value, int depth) throws JSONException {
    if (value == null) return JSONObject.NULL;
    if (value instanceof Double || value instanceof Float) {
      return Double.isFinite(((Number) value).doubleValue()) ? value : String.valueOf(value);
    }
    if (value instanceof Boolean || value instanceof Number || value instanceof String) return value;
    if (value instanceof CharSequence || value instanceof Character) return value.toString();
    if (depth >= MAX_JSON_DEPTH) return new JSONObject().put("type", value.getClass().getName()).put("truncated", true);
    if (value instanceof Bundle) return json((Bundle) value, depth);
    if (value instanceof Collection) return array(((Collection<?>) value).toArray(), depth);
    if (value.getClass().isArray()) return array(value, depth);
    if (value instanceof SparseArray) {
      SparseArray<?> sparse = (SparseArray<?>) value;
      JSONObject json = new JSONObject();
      for (int i = 0; i < sparse.size(); i++) json.put(String.valueOf(sparse.keyAt(i)), value(sparse.valueAt(i), depth + 1));
      return json;
    }
    String text = String.valueOf(value);
    if (text.length() > MAX_TEXT) text = text.substring(0, MAX_TEXT) + "…";
    return new JSONObject().put("type", value.getClass().getName()).put("value", text);
  }

  private static JSONArray array(Object values, int depth) throws JSONException {
    JSONArray array = new JSONArray();
    for (int i = 0; i < Array.getLength(values); i++) array.put(value(Array.get(values, i), depth + 1));
    return array;
  }

  private static JSONObject components(Application app) throws JSONException, PackageManager.NameNotFoundException {
    PackageManager pm = app.getPackageManager();
    PackageInfo pkg = pm.getPackageInfo(app.getPackageName(), PackageManager.GET_ACTIVITIES | PackageManager.GET_SERVICES
        | PackageManager.GET_RECEIVERS | PackageManager.GET_PROVIDERS);
    Intent launcher = pm.getLaunchIntentForPackage(app.getPackageName());
    JSONObject json = new JSONObject();
    if (launcher != null && launcher.getComponent() != null) json.put("launcher", launcher.getComponent().getClassName());
    return json.put("activities", names(pkg.activities)).put("services", names(pkg.services))
        .put("receivers", names(pkg.receivers)).put("providers", names(pkg.providers));
  }

  private static JSONArray names(ComponentInfo[] components) {
    JSONArray names = new JSONArray();
    if (components != null) for (ComponentInfo c : components) names.put(c.name);
    return names;
  }

  /** {@code pkg/.Class} or an intent's action. A service that something is still bound to runs on, as on a device. */
  private static JSONObject stopService(Application app, String what) throws JSONException {
    ComponentName component = ComponentName.unflattenFromString(what);
    Intent intent = component != null ? new Intent().setComponent(component) : new Intent(what).setPackage(app.getPackageName());
    if (app.getPackageManager().resolveService(intent, 0) == null) {
      throw new IllegalArgumentException("no service of " + app.getPackageName() + " is " + what);
    }
    return new JSONObject().put("running", app.stopService(intent));
  }

  private static JSONObject screen(Application app) throws JSONException {
    return new JSONObject().put("interactive", app.getSystemService(PowerManager.class).isInteractive());
  }

  /** What an app asks and hears of the screen's power; apksim's own `lock` stops its activities. */
  private static void turnScreen(Application app, boolean on) throws ReflectiveOperationException {
    PowerManager power = app.getSystemService(PowerManager.class);
    if (power.isInteractive() == on) return;
    // The one thing here that is no Android API: apksim has no command for the display's power, and hides these classes
    // from a plugin's own loader.
    ClassLoader framework = PowerManager.class.getClassLoader();
    Class<?> shadow = Class.forName("org.robolectric.shadows.ShadowPowerManager", true, framework);
    Object of = Class.forName("org.robolectric.shadow.api.Shadow", true, framework).getMethod("extract", Object.class).invoke(null, power);
    shadow.getMethod("turnScreenOn", boolean.class).invoke(of, on);
    app.sendBroadcast(new Intent(on ? Intent.ACTION_SCREEN_ON : Intent.ACTION_SCREEN_OFF).addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY));
  }

  private static final class Front implements Application.ActivityLifecycleCallbacks {
    static Activity started;

    /** Before the activity's own {@code onCreate}; what it is later restored from is the same bundle. */
    @Override
    public void onActivityPreCreated(Activity a, Bundle state) {
      Bundle given = restoring;
      if (given == null || state == null || !a.getClass().getName().equals(restoringOf)) return;
      restoring = null;
      state.clear();
      state.setClassLoader(a.getClassLoader());
      state.putAll(given);
    }

    @Override
    public void onActivityCreated(Activity a, Bundle state) {}

    @Override
    public void onActivityStarted(Activity a) {}

    @Override
    public void onActivityResumed(Activity a) {
      front = new WeakReference<>(a);
      started = a;
    }

    @Override
    public void onActivityPaused(Activity a) {}

    @Override
    public void onActivityStopped(Activity a) {
      if (started == a) started = null;
    }

    @Override
    public void onActivitySaveInstanceState(Activity a, Bundle state) {}

    @Override
    public void onActivityDestroyed(Activity a) {
      if (started == a) started = null;
    }
  }
}
