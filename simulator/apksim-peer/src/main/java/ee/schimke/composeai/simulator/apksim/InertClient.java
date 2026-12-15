package ee.schimke.composeai.simulator.apksim;

import com.google.android.gms.common.ConnectionResult;
import com.google.android.gms.common.api.Api;
import java.lang.reflect.Array;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;

/**
 * What {@code GoogleApiManager} builds for the peer's {@code Wearable.API}: connected, needing no
 * Play services, doing nothing. The Data Layer's clients answer every call themselves and never
 * queue work on it; without it the manager's {@code buildClient} throws on its handler thread.
 */
public final class InertClient {
  private InertClient() {}

  public static Api.Client create() {
    Class<?> type = Api.Client.class;
    return (Api.Client)
        Proxy.newProxyInstance(
            type.getClassLoader(),
            new Class<?>[] {type},
            (proxy, method, args) -> {
              Class<?> r = method.getReturnType();
              switch (method.getName()) {
                case "isConnected":
                  return true;
                case "requiresGooglePlayServices":
                case "requiresSignIn":
                  return false;
                case "getRequiredFeatures":
                case "getAvailableFeatures":
                  return Array.newInstance(r.getComponentType(), 0);
                case "toString":
                  return "android-simulator apksim inert Wearable client";
                case "hashCode":
                  return System.identityHashCode(proxy);
                case "equals":
                  return proxy == args[0];
                default:
              }
              if (method.getName().equals("connect") && args != null && args.length == 1) {
                reportConnected(args[0]);
              }
              if (r == boolean.class) return false;
              if (r == int.class) return 0;
              if (r == long.class) return 0L;
              return null;
            });
  }

  /** A {@code ConnectionProgressReportCallbacks}: told the connection succeeded. */
  private static void reportConnected(Object callbacks) throws ReflectiveOperationException {
    for (Method m : callbacks.getClass().getMethods()) {
      if (m.getName().equals("onReportServiceBinding")) {
        m.setAccessible(true);
        m.invoke(callbacks, new ConnectionResult(ConnectionResult.SUCCESS));
      }
    }
  }
}
