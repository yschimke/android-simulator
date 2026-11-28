package ee.schimke.composeai.simulator.gms.utilities;

import android.app.Application;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.Executor;

/**
 * Simulation backing {@code com.google.android.gms.security.ProviderInstaller}.
 *
 * <p>When {@link PlayServices} is available, {@link #installIfNeeded(ClassLoader)} succeeds as a
 * no-op and {@link #installIfNeededAsync(ClassLoader, Object)} invokes {@code
 * onProviderInstalled()} on the main thread. When Play services is unavailable, the sync overload
 * throws {@code GooglePlayServicesNotAvailableException} and the async overload invokes {@code
 * onProviderInstallFailed(status, null)}.
 */
public final class ProviderInstallerSim {

  private static final String NOT_AVAILABLE_EXCEPTION =
      "com.google.android.gms.common.GooglePlayServicesNotAvailableException";
  private static final String LISTENER_INTERFACE =
      "com.google.android.gms.security.ProviderInstaller$ProviderInstallListener";

  private static volatile ProviderInstallerSim active;

  private final Application app;
  private final Executor main;

  private ProviderInstallerSim(Application app, Executor main) {
    this.app = app;
    this.main = main;
  }

  public static ProviderInstallerSim install(Application app) {
    ProviderInstallerSim existing = active;
    if (existing != null && existing.app == app) return existing;
    Handler handler = new Handler(Looper.getMainLooper());
    ProviderInstallerSim engine = new ProviderInstallerSim(app, handler::post);
    active = engine;
    return engine;
  }

  static ProviderInstallerSim installForTest(Executor main) {
    ProviderInstallerSim engine = new ProviderInstallerSim(null, main);
    active = engine;
    return engine;
  }

  public static ProviderInstallerSim current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public static ProviderInstallerSim getOrCreate() {
    ProviderInstallerSim cur = active;
    if (cur != null) return cur;
    ProviderInstallerSim created =
        new ProviderInstallerSim(null, GmsUtilitiesTasks.defaultMainExecutor());
    active = created;
    return created;
  }

  /**
   * Simulates {@code ProviderInstaller.installIfNeeded(Context)}. No-op when Play services is
   * available; throws {@code GooglePlayServicesNotAvailableException} otherwise.
   */
  public void installIfNeeded(ClassLoader loader) {
    int status = PlayServices.status(0);
    if (status == PlayServices.SUCCESS) return;
    Throwable ex = newNotAvailableException(loader, status);
    sneakyThrow(ex);
  }

  /**
   * Simulates {@code ProviderInstaller.installIfNeededAsync(Context, ProviderInstallListener)},
   * dispatching the callback on the main executor.
   */
  public void installIfNeededAsync(ClassLoader loader, Object listener) {
    if (listener == null) return;
    int status = PlayServices.status(0);
    main.execute(
        () -> {
          try {
            Class<?> target = resolveListenerType(loader, listener);
            if (status == PlayServices.SUCCESS) {
              Method m = target.getMethod("onProviderInstalled");
              m.setAccessible(true);
              m.invoke(listener);
            } else {
              Method m = target.getMethod("onProviderInstallFailed", int.class, Intent.class);
              m.setAccessible(true);
              m.invoke(listener, status, null);
            }
          } catch (ReflectiveOperationException ignored) {
          }
        });
  }

  private static Class<?> resolveListenerType(ClassLoader loader, Object listener) {
    try {
      Class<?> iface = Class.forName(LISTENER_INTERFACE, false, loader);
      if (iface.isInstance(listener)) return iface;
    } catch (ClassNotFoundException ignored) {
    }
    return listener.getClass();
  }

  private static Throwable newNotAvailableException(ClassLoader loader, int status) {
    try {
      Class<?> cls = Class.forName(NOT_AVAILABLE_EXCEPTION, false, loader);
      Constructor<?> ctor = cls.getDeclaredConstructor(int.class);
      ctor.setAccessible(true);
      return (Throwable) ctor.newInstance(status);
    } catch (ReflectiveOperationException e) {
      return new IllegalStateException("Google Play Services not available (" + status + ")", e);
    }
  }

  @SuppressWarnings("unchecked")
  private static <E extends Throwable> void sneakyThrow(Throwable t) throws E {
    throw (E) t;
  }
}
