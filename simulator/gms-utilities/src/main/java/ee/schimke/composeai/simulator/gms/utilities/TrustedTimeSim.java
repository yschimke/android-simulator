package ee.schimke.composeai.simulator.gms.utilities;

import android.app.Application;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.PlayServices;
import ee.schimke.composeai.simulator.SimulatorClock;
import java.lang.reflect.Proxy;
import java.time.Instant;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.LongSupplier;

/**
 * Simulation engine for Google Play services Trusted Time ({@code com.google.android.gms.time}).
 *
 * <p>Returns a simulated {@code TrustedTimeClient} whose {@code computeCurrentUnixEpochMillis()}
 * and {@code computeCurrentInstant()} read from {@link SimulatorClock#nowMillis()} so apps using
 * Trusted Time respect the simulator's pinned, frozen, or scaled clock.
 */
public final class TrustedTimeSim {

  private static final String TRUSTED_TIME_CLIENT =
      "com.google.android.gms.time.TrustedTimeClient";

  static {
    PlayServices.registerSimulatedApi(TrustedTimeSim::isTrustedTimeClient);
  }

  static boolean isTrustedTimeClient(Object api) {
    if (api == null) return false;
    for (Class<?> iface : api.getClass().getInterfaces()) {
      if (TRUSTED_TIME_CLIENT.equals(iface.getName())) return true;
    }
    return false;
  }

  private static volatile TrustedTimeSim active;

  private final Application app;
  private final Executor main;
  private final LongSupplier clock;

  private TrustedTimeSim(Application app, Executor main, LongSupplier clock) {
    this.app = app;
    this.main = main;
    this.clock = clock;
  }

  public static TrustedTimeSim install(Application app) {
    TrustedTimeSim existing = active;
    if (existing != null && existing.app == app) return existing;
    Handler handler = new Handler(Looper.getMainLooper());
    TrustedTimeSim engine = new TrustedTimeSim(app, handler::post, SimulatorClock::nowMillis);
    active = engine;
    return engine;
  }

  static TrustedTimeSim installForTest(Executor main, LongSupplier clock) {
    TrustedTimeSim engine =
        new TrustedTimeSim(null, main, clock != null ? clock : SimulatorClock::nowMillis);
    active = engine;
    return engine;
  }

  public static TrustedTimeSim current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static TrustedTimeSim getOrCreate() {
    TrustedTimeSim cur = active;
    if (cur != null) return cur;
    TrustedTimeSim created =
        new TrustedTimeSim(
            null, GmsUtilitiesTasks.defaultMainExecutor(), SimulatorClock::nowMillis);
    active = created;
    return created;
  }

  /** Handles {@code TrustedTime.createClient(Context)}, returning a {@code Task<TrustedTimeClient>}. */
  public Object createClient(ClassLoader loader) {
    Exception psErr = GmsUtilitiesTasks.playServicesError(loader);
    if (psErr != null) {
      return GmsUtilitiesTasks.deferredFailure(loader, main, psErr);
    }
    Object proxy = newClientProxy(loader);
    if (proxy == null) {
      return GmsUtilitiesTasks.deferredFailure(
          loader,
          main,
          GmsUtilitiesTasks.apiException(
              loader, GmsUtilitiesTasks.STATUS_ERROR, "TrustedTimeClient interface not found"));
    }
    return GmsUtilitiesTasks.deferredResult(loader, main, proxy);
  }

  private Object newClientProxy(ClassLoader loader) {
    try {
      Class<?> iface = Class.forName(TRUSTED_TIME_CLIENT, false, loader);
      if (!iface.isInterface()) return null;
      AtomicBoolean disposed = new AtomicBoolean(false);
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (p, method, args) -> {
            String name = method.getName();
            Object[] safeArgs = args == null ? new Object[0] : args;
            switch (name) {
              case "toString":
                return "SimulatedTrustedTimeClient";
              case "hashCode":
                return System.identityHashCode(p);
              case "equals":
                return safeArgs.length == 1 && p == safeArgs[0];
              case "computeCurrentUnixEpochMillis":
                if (disposed.get() || PlayServices.status(0) != PlayServices.SUCCESS) return null;
                return Long.valueOf(clock.getAsLong());
              case "computeCurrentInstant":
                if (disposed.get() || PlayServices.status(0) != PlayServices.SUCCESS) return null;
                return Instant.ofEpochMilli(clock.getAsLong());
              case "dispose":
                disposed.set(true);
                return GmsUtilitiesTasks.deferredResult(loader, main, null);
              default:
                return defaultReturn(method.getReturnType(), loader);
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object defaultReturn(Class<?> returnType, ClassLoader loader) {
    if ("com.google.android.gms.tasks.Task".equals(returnType.getName())) {
      Exception psErr = GmsUtilitiesTasks.playServicesError(loader);
      if (psErr != null) return GmsUtilitiesTasks.deferredFailure(loader, main, psErr);
      return GmsUtilitiesTasks.deferredResult(loader, main, null);
    }
    if (returnType == boolean.class) return false;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    return null;
  }
}
