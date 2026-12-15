package spike.inject;

import android.util.Log;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Arrays;

/**
 * Interposes on the app's binder proxies for activity / activity_task (android.util.Singleton
 * instances held by ActivityManager and ActivityTaskManager). droidsim's own ActivityService
 * refuses calls that name another package; a bus peer would forward those to the device bus
 * (serviceBind, provider, intent, foreground). The spike only logs what it would forward and
 * answers startActivity for a foreign package itself.
 */
public final class Hooks {
  static final String T = "SPIKE";

  public static void install() {
    wrap("android.app.ActivityManager", "IActivityManagerSingleton", "android.app.IActivityManager");
    wrap("android.app.ActivityTaskManager", "IActivityTaskManagerSingleton", "android.app.IActivityTaskManager");
  }

  static void wrap(String holder, String field, String iface) {
    try {
      Field f = Class.forName(holder).getDeclaredField(field);
      f.setAccessible(true);
      Object singleton = f.get(null);
      Class<?> sc = Class.forName("android.util.Singleton");
      Object real = sc.getMethod("get").invoke(singleton);
      Field inst = sc.getDeclaredField("mInstance");
      inst.setAccessible(true);
      Class<?> i = Class.forName(iface);
      Object proxy = Proxy.newProxyInstance(i.getClassLoader(), new Class<?>[] {i}, (p, m, a) -> {
        Object r = intercept(m, a);
        if (r != NOT_HANDLED) return r;
        try {
          return m.invoke(real, a);
        } catch (InvocationTargetException e) {
          throw e.getCause();
        }
      });
      inst.set(singleton, proxy);
      Log.i(T, "hooked " + holder + "." + field + " (" + real.getClass().getName() + ")");
    } catch (Throwable e) {
      Log.e(T, "hook " + holder + " failed", e);
    }
  }

  static final Object NOT_HANDLED = new Object();

  static Object intercept(Method m, Object[] a) {
    String n = m.getName();
    switch (n) {
      case "bindServiceInstance":
      case "getContentProvider":
      case "broadcastIntentWithFeature":
        Log.i(T, "bus-forward candidate " + n + " " + brief(a));
        return NOT_HANDLED;
      case "startActivity":
        for (Object o : a) {
          if (o instanceof android.content.Intent) {
            android.content.Intent in = (android.content.Intent) o;
            if (in.getComponent() != null && !in.getComponent().getPackageName().equals("spike.probe")) {
              Log.i(T, "bus-forward startActivity " + in + " -> answered START_SUCCESS locally");
              return 0; // ActivityManager.START_SUCCESS
            }
          }
        }
        return NOT_HANDLED;
      default:
        return NOT_HANDLED;
    }
  }

  static String brief(Object[] a) {
    if (a == null) return "[]";
    StringBuilder b = new StringBuilder("[");
    for (Object o : a) {
      String s = String.valueOf(o);
      b.append(s.length() > 80 ? s.substring(0, 80) + "..." : s).append(", ");
    }
    return b.append("]").toString();
  }
}
