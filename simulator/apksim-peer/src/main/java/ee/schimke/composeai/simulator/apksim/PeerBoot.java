package ee.schimke.composeai.simulator.apksim;

import android.util.Log;
import java.io.File;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * The apksim peer's entry point: droidsim's {@code main_class} for an experimental apksim device
 * that joins a Wear pairing ({@code --experimental}, docs/SIMULATOR.md). It relies on apksim
 * internals: the launcher's {@code main_class}, {@code com.droidsim.Bootstrap.main}, and the
 * framework's own {@code ActivityManager} singleton and {@code DexPathList}.
 *
 * <p>Before droidsim's {@code Bootstrap} runs it
 *
 * <ol>
 *   <li>copies the launch's {@code composeai.simulator.*} system properties (apksim's {@code --set
 *       'sysprop = ...'}) into Java's, where the shared Data Layer reads them;
 *   <li>puts a lazy proxy into {@code ActivityManager.IActivityManagerSingleton}. When the app calls
 *       {@code finishAttachApplication} (its class loader exists, {@code Application.onCreate} has
 *       run, no activity has started) the proxy puts this jar's dex in front of the app's {@code
 *       PathClassLoader}: the app's {@code com.google.android.gms.wearable.Wearable} then resolves
 *       to this jar's, which links against the app's own Play services.
 * </ol>
 *
 * Then it hands {@code args} to {@code Bootstrap.main}.
 */
public final class PeerBoot {
  static final String TAG = "android-simulator";
  static final String JAR_NAME = "apksim-peer.jar";

  /** The Java system properties the launch sets as apksim sysprops; see {@link #copyProperties}. */
  static final String[] PROPERTIES = {
    "composeai.simulator.datalayer.hub",
    "composeai.simulator.datalayer.node",
    "composeai.simulator.datalayer.name",
    "composeai.simulator.datalayer.requestTimeoutMs",
    "composeai.simulator.wearCompanion",
    "composeai.simulator.playServices",
  };

  private PeerBoot() {}

  public static void main(String[] args) throws Throwable {
    // The shared Data Layer reports on System.err, which apksim does not show; stdout is left
    // alone, as droidsim's DROIDSIM-RUN lines there are how apksim-bridge follows the app.
    System.setErr(LogStream.of(Log.WARN, TAG));
    copyProperties();
    String jar = peerJar(System.getProperty("java.class.path", ""));
    installAttachHook(jar);
    Log.i(TAG, "apksim peer (experimental): Data Layer shim " + jar);
    try {
      Class.forName("com.droidsim.Bootstrap")
          .getMethod("main", String[].class)
          .invoke(null, (Object) args);
    } catch (InvocationTargetException e) {
      throw e.getCause();
    }
  }

  /**
   * Copies {@link #PROPERTIES} from apksim's system properties into Java's. Run again once the app
   * attaches: before {@code Bootstrap} has loaded the launcher's property store they read empty.
   */
  static void copyProperties() {
    StringBuilder copied = new StringBuilder();
    for (String key : PROPERTIES) {
      String value = sysprop(key);
      if (value != null && !value.isEmpty()) {
        System.setProperty(key, value);
        copied.append(' ').append(key).append('=').append(value);
      }
    }
    if (copied.length() > 0) Log.i(TAG, "apksim peer: properties" + copied);
  }

  /** The classpath entry that is this jar; the first entry if none is named {@link #JAR_NAME}. */
  static String peerJar(String classPath) {
    String[] entries = classPath.split(File.pathSeparator);
    for (String entry : entries) {
      if (new File(entry).getName().equals(JAR_NAME)) return entry;
    }
    return entries[0];
  }

  static String sysprop(String key) {
    try {
      return (String)
          Class.forName("android.os.SystemProperties")
              .getMethod("get", String.class)
              .invoke(null, key);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private static void installAttachHook(String jar) throws ReflectiveOperationException {
    Field field =
        Class.forName("android.app.ActivityManager").getDeclaredField("IActivityManagerSingleton");
    field.setAccessible(true);
    Object singleton = field.get(null);
    Field instance = Class.forName("android.util.Singleton").getDeclaredField("mInstance");
    instance.setAccessible(true);
    Class<?> iface = Class.forName("android.app.IActivityManager");
    Object[] real = new Object[1];
    boolean[] prepended = new boolean[1];
    Object proxy =
        Proxy.newProxyInstance(
            iface.getClassLoader(),
            new Class<?>[] {iface},
            (p, method, a) -> {
              if (real[0] == null) real[0] = activityManager();
              if (method.getName().equals("finishAttachApplication") && !prepended[0]) {
                prepended[0] = true;
                copyProperties();
                prepend(jar);
              }
              try {
                return method.invoke(real[0], a);
              } catch (InvocationTargetException e) {
                throw e.getCause();
              }
            });
    instance.set(singleton, proxy);
  }

  private static Object activityManager() throws ReflectiveOperationException {
    Object binder =
        Class.forName("android.os.ServiceManager")
            .getMethod("getService", String.class)
            .invoke(null, "activity");
    return Class.forName("android.app.IActivityManager$Stub")
        .getMethod("asInterface", android.os.IBinder.class)
        .invoke(null, binder);
  }

  /**
   * Starts the app's Data Layer node now, as the Robolectric simulator does at boot, not at the
   * app's first {@code Wearable.get*Client()}: an app that only receives (a manifest {@code
   * WearableListenerService}) is on the hub and in its peers' node lists all the same. The node is
   * the shim's, loaded by the app's class loader; an app without play-services-wearable has none.
   */
  static void startNode(android.app.Application app, ClassLoader loader) {
    try {
      java.lang.reflect.Method start =
          loader
              .loadClass("ee.schimke.composeai.simulator.DataLayer")
              .getDeclaredMethod("start", android.app.Application.class);
      start.setAccessible(true);
      start.invoke(null, app);
    } catch (LinkageError | ClassNotFoundException e) {
      Log.i(TAG, "apksim peer: " + app.getPackageName() + " has no Wearable API: " + e);
    } catch (java.lang.reflect.InvocationTargetException e) {
      if (e.getCause() instanceof LinkageError) {
        Log.i(TAG, "apksim peer: " + app.getPackageName() + " has no Wearable API: " + e.getCause());
      } else {
        Log.e(TAG, "apksim peer: cannot start the Data Layer node", e.getCause());
      }
    } catch (ReflectiveOperationException e) {
      Log.e(TAG, "apksim peer: cannot start the Data Layer node", e);
    }
  }

  /** Puts [jar]'s dex elements ahead of the running app's class loader's own. */
  static void prepend(String jar) {
    try {
      android.app.Application app = org.robolectric.RuntimeEnvironment.getApplication();
      ClassLoader loader = app.getClassLoader();
      // No check for a Wearable the app loaded already: on ART, findLoadedClass on a
      // BaseDexClassLoader defines a class from the loader's dex files, so asking would load it.
      Field pathList = dalvik.system.BaseDexClassLoader.class.getDeclaredField("pathList");
      pathList.setAccessible(true);
      Object appList = pathList.get(loader);
      Object peerList = pathList.get(new dalvik.system.PathClassLoader(jar, null));
      Field elements = appList.getClass().getDeclaredField("dexElements");
      elements.setAccessible(true);
      Object[] own = (Object[]) elements.get(appList);
      Object[] peer = (Object[]) elements.get(peerList);
      Object[] both =
          (Object[]) Array.newInstance(own.getClass().getComponentType(), peer.length + own.length);
      System.arraycopy(peer, 0, both, 0, peer.length);
      System.arraycopy(own, 0, both, peer.length, own.length);
      elements.set(appList, both);
      Log.i(TAG, "apksim peer: Data Layer shim ahead of " + app.getPackageName() + "'s classes");
      startNode(app, loader);
    } catch (ReflectiveOperationException | RuntimeException e) {
      Log.e(TAG, "apksim peer: cannot put the Data Layer shim in the app's class loader", e);
    }
  }
}
