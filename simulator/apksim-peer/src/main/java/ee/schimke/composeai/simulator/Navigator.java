package ee.schimke.composeai.simulator;

import android.app.Application;
import android.app.Service;
import android.content.ComponentName;
import android.os.Binder;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * apksim's stand-in for the one {@code Navigator} call the shared Data Layer makes: a manifest
 * {@code WearableListenerService}, created once as the framework creates a service ({@code
 * Service.attach}, then {@code onCreate}) in the app's own process, as Play services binds it.
 * apksim's activity manager starts services only through {@code bindService}, which hands back the
 * service's binder, not the object the Data Layer calls.
 */
public final class Navigator {
  private static final Map<ComponentName, Service> services = new HashMap<>();

  private Navigator() {}

  public static synchronized Service serviceFor(ComponentName component) {
    Service existing = services.get(component);
    if (existing != null) return existing;
    try {
      Application app = org.robolectric.RuntimeEnvironment.getApplication();
      Service service =
          (Service)
              app.getClassLoader()
                  .loadClass(component.getClassName())
                  .getDeclaredConstructor()
                  .newInstance();
      Class<?> threadClass = Class.forName("android.app.ActivityThread");
      Object thread = threadClass.getMethod("currentActivityThread").invoke(null);
      Object activityManager =
          Class.forName("android.app.ActivityManager").getMethod("getService").invoke(null);
      Method attach = null;
      for (Method m : Service.class.getDeclaredMethods()) {
        if (m.getName().equals("attach") && m.getParameterCount() == 6) attach = m;
      }
      if (attach == null) throw new NoSuchMethodException("Service.attach");
      attach.setAccessible(true);
      attach.invoke(
          service, app, thread, component.getClassName(), new Binder(), app, activityManager);
      service.onCreate();
      services.put(component, service);
      return service;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("apksim peer: cannot create " + component, e);
    }
  }
}
