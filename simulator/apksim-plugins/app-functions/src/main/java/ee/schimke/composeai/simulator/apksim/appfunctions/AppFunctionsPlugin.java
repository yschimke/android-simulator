package ee.schimke.composeai.simulator.apksim.appfunctions;

import android.app.Application;
import dev.apksim.plugin.ApksimPlugin;
import dev.apksim.plugin.PluginContext;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.util.Map;

/**
 * {@code getSystemService(AppFunctionManager.class)} on apksim, which has no {@code app_function} service: the framework's
 * manager looks functions up in the device's document index (AppSearch), which is not simulated either. README.md.
 */
public final class AppFunctionsPlugin implements ApksimPlugin {
  private static final String SERVICE = "app_function";

  private Object original;

  @Override
  public String id() {
    return "app-functions";
  }

  @Override
  public void onInstall(PluginContext context) {
    AppFunctionsManager manager = new AppFunctionsManager(context.application());
    try {
      Class<?> fetcher = Class.forName("android.app.SystemServiceRegistry$ServiceFetcher");
      Object ours = Proxy.newProxyInstance(fetcher.getClassLoader(), new Class<?>[] {fetcher}, (proxy, method, args) -> {
        switch (method.getName()) {
          case "getService":
            return manager;
          case "supportsFetchWithoutContext":
            return false;
          case "equals":
            return proxy == args[0];
          case "hashCode":
            return System.identityHashCode(proxy);
          default:
            return "app-functions";
        }
      });
      Object before = fetchers().put(SERVICE, ours);
      if (original == null) original = before;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("App Functions: this framework has no " + SERVICE, e);
    }
  }

  @Override
  public void close() {
    if (original == null) return;
    try {
      fetchers().put(SERVICE, original);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
    original = null;
  }

  @SuppressWarnings("unchecked")
  private static Map<String, Object> fetchers() throws ReflectiveOperationException {
    Field field = Class.forName("android.app.SystemServiceRegistry").getDeclaredField("SYSTEM_SERVICE_FETCHERS");
    field.setAccessible(true);
    return (Map<String, Object>) field.get(null);
  }
}
