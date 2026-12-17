package ee.schimke.composeai.simulator.gms.utilities;

import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.Executor;

/**
 * Reflection bridge for Play services' {@code Task}, {@code TaskCompletionSource}, {@code Status},
 * and {@code ApiException} loaded from the app's class loader.
 */
final class GmsUtilitiesTasks {

  static final int STATUS_ERROR = 13;

  private GmsUtilitiesTasks() {}

  static Executor defaultMainExecutor() {
    try {
      Looper mainLooper = Looper.getMainLooper();
      if (mainLooper != null) {
        Handler h = new Handler(mainLooper);
        return h::post;
      }
    } catch (RuntimeException | LinkageError ignored) {
    }
    return Runnable::run;
  }

  static Object deferredResult(ClassLoader loader, Executor main, Object value) {
    try {
      Class<?> tcsClass =
          Class.forName("com.google.android.gms.tasks.TaskCompletionSource", false, loader);
      Object tcs = tcsClass.getDeclaredConstructor().newInstance();
      Method trySetResult = tcsClass.getMethod("trySetResult", Object.class);
      Object task = tcsClass.getMethod("getTask").invoke(tcs);
      main.execute(
          () -> {
            try {
              trySetResult.invoke(tcs, value);
            } catch (ReflectiveOperationException ignored) {
            }
          });
      return task;
    } catch (ReflectiveOperationException e) {
      return immediateResult(loader, value);
    }
  }

  /**
   * A task that [work] completes from a thread of its own (named [thread]): its value as the
   * result, what it throws as the failure, each delivered on [main]. For work that blocks, such as
   * a network fetch.
   */
  static Object deferredAsync(
      ClassLoader loader, Executor main, String thread, java.util.concurrent.Callable<?> work) {
    try {
      Class<?> tcsClass =
          Class.forName("com.google.android.gms.tasks.TaskCompletionSource", false, loader);
      Object tcs = tcsClass.getDeclaredConstructor().newInstance();
      Method trySetResult = tcsClass.getMethod("trySetResult", Object.class);
      Method trySetException = tcsClass.getMethod("trySetException", Exception.class);
      Object task = tcsClass.getMethod("getTask").invoke(tcs);
      Thread worker =
          new Thread(
              () -> {
                Object value = null;
                Exception error = null;
                try {
                  value = work.call();
                } catch (Exception e) {
                  error = e;
                }
                Object result = value;
                Exception failure = error;
                main.execute(
                    () -> {
                      try {
                        if (failure != null) trySetException.invoke(tcs, failure);
                        else trySetResult.invoke(tcs, result);
                      } catch (ReflectiveOperationException ignored) {
                      }
                    });
              },
              thread);
      worker.setDaemon(true);
      worker.start();
      return task;
    } catch (ReflectiveOperationException e) {
      try {
        return immediateResult(loader, work.call());
      } catch (Exception failure) {
        return immediateFailure(loader, failure);
      }
    }
  }

  static Object deferredFailure(ClassLoader loader, Executor main, Exception error) {
    try {
      Class<?> tcsClass =
          Class.forName("com.google.android.gms.tasks.TaskCompletionSource", false, loader);
      Object tcs = tcsClass.getDeclaredConstructor().newInstance();
      Method trySetException = tcsClass.getMethod("trySetException", Exception.class);
      Object task = tcsClass.getMethod("getTask").invoke(tcs);
      main.execute(
          () -> {
            try {
              trySetException.invoke(tcs, error);
            } catch (ReflectiveOperationException ignored) {
            }
          });
      return task;
    } catch (ReflectiveOperationException e) {
      return immediateFailure(loader, error);
    }
  }

  private static Object immediateResult(ClassLoader loader, Object value) {
    try {
      return Class.forName("com.google.android.gms.tasks.Tasks", false, loader)
          .getMethod("forResult", Object.class)
          .invoke(null, value);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Play services Tasks.forResult failed", e);
    }
  }

  private static Object immediateFailure(ClassLoader loader, Exception error) {
    try {
      return Class.forName("com.google.android.gms.tasks.Tasks", false, loader)
          .getMethod("forException", Exception.class)
          .invoke(null, error);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Play services Tasks.forException failed", e);
    }
  }

  static Exception apiException(ClassLoader loader, int statusCode, String message) {
    try {
      Class<?> statusClass =
          Class.forName("com.google.android.gms.common.api.Status", false, loader);
      Object status = newStatus(statusClass, statusCode, message);
      Constructor<?> ctor =
          Class.forName("com.google.android.gms.common.api.ApiException", false, loader)
              .getDeclaredConstructor(statusClass);
      ctor.setAccessible(true);
      return (Exception) ctor.newInstance(status);
    } catch (ReflectiveOperationException e) {
      return new IllegalStateException("GMS ApiException(" + statusCode + "): " + message, e);
    }
  }

  static Exception playServicesError(ClassLoader loader) {
    int status = PlayServices.status(0);
    if (status == PlayServices.SUCCESS) return null;
    return apiException(loader, status, "Play Services unavailable (" + status + ")");
  }

  /**
   * As {@link #playServicesError(ClassLoader)}, and on a watch, where Play services has no [api]
   * (Block Store, Restore Credentials; measured on Wear OS 6), its {@code API_UNAVAILABLE}.
   */
  static Exception playServicesError(ClassLoader loader, String api) {
    Exception error = playServicesError(loader);
    if (error != null || !onWatch()) return error;
    return apiException(
        loader,
        API_UNAVAILABLE,
        "API: "
            + api
            + " is not available on this device. Connection failed with: ConnectionResult{"
            + "statusCode=API_UNAVAILABLE, resolution=null, message=null}");
  }

  /** {@code CommonStatusCodes.API_NOT_CONNECTED} (17): a client of an API the device lacks. */
  static final int API_UNAVAILABLE = 17;

  /** Whether the simulated device is a watch: the launch's form factor ({@code FormFactor}). */
  static boolean onWatch() {
    return "wear"
        .equalsIgnoreCase(System.getProperty("composeai.simulator.formFactor", "phone").trim());
  }

  private static Object newStatus(Class<?> statusClass, int code, String message)
      throws ReflectiveOperationException {
    try {
      Constructor<?> c = statusClass.getDeclaredConstructor(int.class, String.class);
      c.setAccessible(true);
      return c.newInstance(code, message);
    } catch (NoSuchMethodException ignored) {
      Constructor<?> c = statusClass.getDeclaredConstructor(int.class);
      c.setAccessible(true);
      return c.newInstance(code);
    }
  }
}
