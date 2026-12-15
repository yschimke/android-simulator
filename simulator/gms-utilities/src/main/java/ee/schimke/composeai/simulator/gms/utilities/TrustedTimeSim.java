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
              case "getLatestTimeSignal":
                if (disposed.get() || PlayServices.status(0) != PlayServices.SUCCESS) return null;
                return timeSignal(loader);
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

  /**
   * The estimated error of a signal's acquisition, as Play services 26.48 reports it on an
   * emulator synced to network time.
   */
  static final long ACQUISITION_ERROR_MS = 5;

  /**
   * The latest time signal, as Play services gives it: {@code getAcquisitionEstimatedErrorMillis}
   * {@value #ACQUISITION_ERROR_MS}, and {@code computeCurrentInstant} the simulator's clock with no
   * estimated error. Its {@code Ticks} are null: Play services makes them through an obfuscated
   * factory.
   */
  private Object timeSignal(ClassLoader loader) {
    try {
      Class<?> signalType =
          Class.forName("com.google.android.gms.time.trustedtime.TimeSignal", false, loader);
      Class<?> instantType =
          Class.forName("com.google.android.gms.time.trustedtime.ComputedInstant", false, loader);
      Class<?> ticksType = Class.forName("com.google.android.gms.time.Ticks", false, loader);
      java.lang.reflect.Constructor<?> computed =
          instantType.getConstructor(signalType, long.class, Long.class, ticksType);
      Object ticker = ticker(loader);
      // No ticker to make Ticks with (a client library that moved it): no signal, as before.
      if (ticker == null) return null;
      java.lang.reflect.Method ticks =
          Class.forName("com.google.android.gms.time.Ticker", false, loader).getMethod("ticks");
      java.lang.reflect.Method millisUntil = ticksType.getMethod("millisUntil", ticksType);
      // The signal's acquisition: its ticks and the time then, fixed for the signal's life, so an
      // app can age it and compute the instant of an earlier event's ticks.
      Object acquired = ticks.invoke(ticker);
      long acquiredMillis = clock.getAsLong();
      Object[] self = new Object[1];
      self[0] =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {signalType},
              (p, method, args) -> {
                switch (method.getName()) {
                  case "getAcquisitionEstimatedErrorMillis":
                    return ACQUISITION_ERROR_MS;
                  case "getAcquisitionEstimatedError":
                    return java.time.Duration.ofMillis(ACQUISITION_ERROR_MS);
                  case "getAcquisitionTicks":
                    return acquired;
                  case "computeCurrentInstant":
                    {
                      // Now on the simulator's clock (pinned, frozen or scaled), as the client's
                      // own computeCurrentInstant is.
                      Object now = ticks.invoke(ticker);
                      return computed.newInstance(self[0], clock.getAsLong(), null, now);
                    }
                  case "computeInstantAt":
                    {
                      // The instant at the given ticks: the acquisition time plus their offset.
                      Object at = args[0];
                      long elapsed = (Long) millisUntil.invoke(acquired, at);
                      return computed.newInstance(self[0], acquiredMillis + elapsed, null, at);
                    }
                  case "toString":
                    return "SimulatedTimeSignal";
                  case "hashCode":
                    return System.identityHashCode(p);
                  case "equals":
                    return args != null && args.length == 1 && p == args[0];
                  default:
                    return null;
                }
              });
      return self[0];
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }

  private volatile Object ticker;

  /**
   * The client library's elapsed-realtime {@code Ticker}, which makes the {@code Ticks} a {@code
   * ComputedInstant} needs: Play services' own is an obfuscated class of {@code
   * com.google.android.gms.internal.time}, so it is found by shape (a concrete {@code Ticker} with a
   * {@code (Long, int)} constructor), not by name. Null when there is none.
   */
  private Object ticker(ClassLoader loader) {
    Object found = ticker;
    if (found != null) return found;
    try {
      Class<?> tickerType = Class.forName("com.google.android.gms.time.Ticker", false, loader);
      String letters = "abcdefghijklmnopqrstuvwxyz";
      for (int i = 0; i < letters.length() && found == null; i++) {
        for (int j = 0; j < letters.length() && found == null; j++) {
          Class<?> candidate;
          try {
            candidate =
                Class.forName(
                    "com.google.android.gms.internal.time.zz" + letters.charAt(i) + letters.charAt(j),
                    false,
                    loader);
          } catch (ClassNotFoundException | LinkageError e) {
            continue;
          }
          if (!tickerType.isAssignableFrom(candidate)
              || java.lang.reflect.Modifier.isAbstract(candidate.getModifiers())) {
            continue;
          }
          try {
            java.lang.reflect.Constructor<?> constructor =
                candidate.getDeclaredConstructor(Long.class, int.class);
            constructor.setAccessible(true);
            found = constructor.newInstance(null, 1);
          } catch (ReflectiveOperationException e) {
            // Not the elapsed-realtime ticker.
          }
        }
      }
    } catch (ClassNotFoundException e) {
      return null;
    }
    ticker = found;
    return found;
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
