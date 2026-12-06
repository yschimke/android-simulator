package ee.schimke.composeai.simulator.shadows;

import android.os.Build;
import android.os.PowerManager;
import ee.schimke.composeai.simulator.WorldServices;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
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

  /** Listeners [adoptListeners] moved to the world, to the manager that registered them there. */
  private static final Map<Object, PowerManager> adopted = new ConcurrentHashMap<>();

  /**
   * Registers with the world, through [power], the listeners the app registered with Robolectric's
   * per-app status before the world served {@code thermalservice} (in {@code Application.onCreate},
   * say), so they hear the device's status from now on. Each manager can remove its own.
   */
  public static void adoptListeners(PowerManager power) {
    Set<Object> local =
        ReflectionHelpers.getStaticField(ShadowPowerManager.class, "thermalListeners");
    List<Object> listeners;
    synchronized (local) {
      listeners = new ArrayList<>(local);
      local.clear();
    }
    for (Object listener : listeners) {
      power.addThermalStatusListener((PowerManager.OnThermalStatusChangedListener) listener);
      adopted.put(listener, power);
    }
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
    // One registered before the world came was moved to the manager that adopted it.
    PowerManager owner = adopted.remove(listener);
    if (owner != null && owner != real) {
      owner.removeThermalStatusListener((PowerManager.OnThermalStatusChangedListener) listener);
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
