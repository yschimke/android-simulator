package ee.schimke.composeai.simulator.shadows;

import android.os.Build;
import android.os.PowerManager;
import ee.schimke.composeai.simulator.WorldServices;
import java.util.Map;
import java.util.concurrent.Executor;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowPowerManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * {@code PowerManager}'s thermal status from the device's world when it serves {@code
 * thermalservice} ({@link WorldServices}): the framework's own code runs, calling the {@code
 * IThermalService} it was made with, so every app on the device sees one status and hears its
 * changes. Without a world, Robolectric's per-app status, as before.
 *
 * <p>Robolectric shadows {@code getCurrentThermalStatus}, {@code addThermalStatusListener(listener)}
 * and {@code removeThermalStatusListener}; the executor form of {@code addThermalStatusListener} and
 * {@code getThermalHeadroom} are not shadowed and always reach the service.
 */
@Implements(value = PowerManager.class, isInAndroidSdk = false)
public class SimulatorShadowPowerManager extends ShadowPowerManager {

  private static final String THERMAL = "thermalservice";

  @RealObject private PowerManager real;

  private static boolean fromWorld() {
    return WorldServices.serves(THERMAL);
  }

  /** The {@code IThermalService} proxy {@code PowerManager} was made with. */
  private Object thermalService() {
    return ReflectionHelpers.getField(real, "mThermalService");
  }

  @Implementation(minSdk = Build.VERSION_CODES.Q)
  @Override
  protected int getCurrentThermalStatus() {
    if (!fromWorld()) return super.getCurrentThermalStatus();
    return ReflectionHelpers.callInstanceMethod(thermalService(), "getCurrentThermalStatus");
  }

  @Implementation(minSdk = Build.VERSION_CODES.Q)
  @Override
  protected void addThermalStatusListener(Object listener) {
    if (!fromWorld()) {
      super.addThermalStatusListener(listener);
      return;
    }
    // As the platform's: on the context's main executor, through the unshadowed executor form.
    Executor main = ((android.content.Context) ReflectionHelpers.getField(real, "mContext"))
        .getMainExecutor();
    ReflectionHelpers.callInstanceMethod(
        real,
        "addThermalStatusListener",
        ClassParameter.from(Executor.class, main),
        ClassParameter.from(PowerManager.OnThermalStatusChangedListener.class, listener));
  }

  @Implementation(minSdk = Build.VERSION_CODES.Q)
  @Override
  protected void removeThermalStatusListener(Object listener) {
    if (!fromWorld()) {
      super.removeThermalStatusListener(listener);
      return;
    }
    // The platform's own, which Robolectric replaced: unregister the internal listener it made.
    Map<Object, Object> listeners = ReflectionHelpers.getField(real, "mListenerMap");
    Object internal;
    synchronized (listeners) {
      internal = listeners.remove(listener);
    }
    if (internal == null) return;
    Class<?> type;
    try {
      type = Class.forName("android.os.IThermalStatusListener", false, PowerManager.class.getClassLoader());
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException(e);
    }
    ReflectionHelpers.callInstanceMethod(
        thermalService(),
        "unregisterThermalStatusListener",
        ClassParameter.from(type, internal));
  }
}
