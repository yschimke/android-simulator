package ee.schimke.composeai.simulator.apksim.appfunctions;

import android.app.Application;
import android.os.UserHandle;
import java.lang.reflect.Method;
import java.util.concurrent.Callable;

/** Calls into the app that only the system server may make: Robolectric keeps who calls, and what they were granted. */
final class AsSystem {
  private static final String BINDER = "org.robolectric.shadows.ShadowBinder";
  private static final int UID = 1000;
  private static final int PID = 1;

  private AsSystem() {}

  /** From the framework's loader: a plugin's own is without it. */
  private static Class<?> robolectric(String name) throws ClassNotFoundException {
    return Class.forName(name, true, Application.class.getClassLoader());
  }

  static void call(Application app, String permission, Callable<?> call) throws Exception {
    Object shadow = robolectric("org.robolectric.shadow.api.Shadow").getMethod("extract", Object.class).invoke(null, app);
    shadow.getClass().getMethod("grantPermissions", int.class, int.class, String[].class)
        .invoke(shadow, PID, UID, new String[] {permission});
    Class<?> identity = robolectric(BINDER + "$CallingIdentity");
    Object builder = identity.getMethod("newBuilder").invoke(null);
    Class<?> type = builder.getClass();
    type.getMethod("setUid", int.class).invoke(builder, UID);
    type.getMethod("setPid", int.class).invoke(builder, PID);
    type.getMethod("setUserHandle", UserHandle.class).invoke(builder, UserHandle.getUserHandleForUid(UID));
    Method become = robolectric(BINDER).getMethod("setCallingIdentityForCurrentThread", identity);
    Object before = become.invoke(null, type.getMethod("build").invoke(builder));
    try {
      call.call();
    } finally {
      become.invoke(null, before);
    }
  }
}
