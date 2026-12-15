package spike.wear;

import android.util.Log;
import java.lang.reflect.Array;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Proxy;

/**
 * main_class of the apksim run (--set 'main_class = spike.wear.WearBoot', with this jar first on
 * `classpath`). Before droidsim's Bootstrap runs, it puts a lazy proxy into
 * ActivityManager.IActivityManagerSingleton. When the app calls finishAttachApplication (its
 * class loader exists, Application.onCreate has run, no activity has started), the proxy puts
 * this jar's dex in front of the app's PathClassLoader, so the app's references to
 * com.google.android.gms.wearable.Wearable resolve to ours, which links against the app's own
 * Play services classes. Then it hands the call on to droidsim's ActivityService.
 */
public final class WearBoot {
  static final String T = "SPIKE-WEAR";

  public static void main(String[] args) throws Throwable {
    String jar = System.getProperty("java.class.path").split(":")[0];
    install(jar);
    Class.forName("com.droidsim.Bootstrap").getMethod("main", String[].class).invoke(null, (Object) args);
  }

  static void install(String jar) throws Exception {
    Field f = Class.forName("android.app.ActivityManager").getDeclaredField("IActivityManagerSingleton");
    f.setAccessible(true);
    Object singleton = f.get(null);
    Class<?> sc = Class.forName("android.util.Singleton");
    Field inst = sc.getDeclaredField("mInstance");
    inst.setAccessible(true);
    Class<?> iam = Class.forName("android.app.IActivityManager");
    Object[] real = new Object[1];
    Object proxy = Proxy.newProxyInstance(iam.getClassLoader(), new Class<?>[] {iam}, (p, m, a) -> {
      if (real[0] == null) {
        Object b = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "activity");
        real[0] = Class.forName("android.app.IActivityManager$Stub").getMethod("asInterface", android.os.IBinder.class).invoke(null, b);
      }
      if (m.getName().equals("finishAttachApplication")) prepend(jar);
      try {
        return m.invoke(real[0], a);
      } catch (InvocationTargetException e) {
        throw e.getCause();
      }
    });
    inst.set(singleton, proxy);
    Log.i(T, "WearBoot: IActivityManager proxy installed before Bootstrap; shim " + jar);
  }

  static void prepend(String jar) {
    try {
      android.app.Application app = (android.app.Application)
          Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
      ClassLoader cl = app.getClassLoader();
      Field pl = dalvik.system.BaseDexClassLoader.class.getDeclaredField("pathList");
      pl.setAccessible(true);
      Object appList = pl.get(cl);
      Object shimList = pl.get(new dalvik.system.PathClassLoader(jar, null));
      Field de = appList.getClass().getDeclaredField("dexElements");
      de.setAccessible(true);
      Object[] old = (Object[]) de.get(appList);
      Object[] add = (Object[]) de.get(shimList);
      Object[] both = (Object[]) Array.newInstance(old.getClass().getComponentType(), add.length + old.length);
      System.arraycopy(add, 0, both, 0, add.length);
      System.arraycopy(old, 0, both, add.length, old.length);
      de.set(appList, both);
      Log.i(T, "WearBoot: prepended " + jar + " to " + app.getPackageName() + "'s class loader");
    } catch (Throwable e) {
      Log.e(T, "WearBoot: prepend failed", e);
    }
  }
}
