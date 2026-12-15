package spike.inject;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;

/**
 * The engine route: main_class of a copied launcher.conf. Runs before droidsim's own
 * com.droidsim.Bootstrap, starts a watcher that calls Agent.run once the app's Application
 * exists, then hands over to Bootstrap.main with the same arguments.
 */
public final class Boot {
  public static void main(String[] args) throws Throwable {
    Log.i("SPIKE", "Boot.main before Bootstrap; loader=" + Boot.class.getClassLoader()
        + " args=" + java.util.Arrays.toString(args));
    Thread t = new Thread(() -> {
      for (int i = 0; i < 400; i++) {
        Application app = currentApplication();
        if (app != null) {
          Log.i("SPIKE", "Boot: app " + app.getPackageName() + " is up; app loader=" + app.getClassLoader());
          new Handler(Looper.getMainLooper()).post(() -> Agent.run(app, null));
          return;
        }
        try { Thread.sleep(25); } catch (InterruptedException e) { return; }
      }
      Log.w("SPIKE", "Boot: no application after 10 s");
    }, "spike-boot");
    t.setDaemon(true);
    t.start();
    Class.forName("com.droidsim.Bootstrap").getMethod("main", String[].class).invoke(null, (Object) args);
  }

  static Application currentApplication() {
    try {
      return (Application) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
    } catch (Throwable e) {
      return null;
    }
  }
}
