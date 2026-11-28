package ee.schimke.composeai.simulator.gms.cast;

import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.concurrent.Executor;

/**
 * Reflection bridge for Play services' {@code Task}, {@code TaskCompletionSource}, {@code Status},
 * {@code ApiException}, and Cast {@code PendingResult<MediaChannelResult>} loaded from the app's
 * class loader.
 */
final class GmsCastTasks {

  static final int STATUS_SUCCESS = 0;
  static final int STATUS_ERROR = 13;

  private GmsCastTasks() {}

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
   * Creates an immediate {@code PendingResult<RemoteMediaClient.MediaChannelResult>} when {@code
   * PendingResults} and {@code MediaChannelResult} are available on the app's class loader.
   */
  static Object mediaChannelPendingResult(ClassLoader loader, boolean success) {
    if (loader == null) return null;
    try {
      Class<?> resultIface =
          Class.forName(
              "com.google.android.gms.cast.framework.media.RemoteMediaClient$MediaChannelResult",
              false,
              loader);
      if (!resultIface.isInterface()) return null;
      Class<?> statusClass =
          Class.forName("com.google.android.gms.common.api.Status", false, loader);
      Object status =
          newStatus(statusClass, success ? STATUS_SUCCESS : STATUS_ERROR, success ? "OK" : "ERROR");
      Object mediaResult =
          Proxy.newProxyInstance(
              loader,
              new Class<?>[] {resultIface},
              (p, method, args) -> {
                String name = method.getName();
                if ("getStatus".equals(name)) return status;
                if ("getCustomData".equals(name)) return null;
                if ("getMediaError".equals(name)) return null;
                if ("toString".equals(name)) return "SimulatedMediaChannelResult";
                if ("hashCode".equals(name)) return System.identityHashCode(p);
                if ("equals".equals(name)) return args != null && args.length == 1 && p == args[0];
                return null;
              });
      Class<?> pendingResultsClass =
          Class.forName("com.google.android.gms.common.api.PendingResults", false, loader);
      Class<?> baseResultClass =
          Class.forName("com.google.android.gms.common.api.Result", false, loader);
      for (Method m : pendingResultsClass.getMethods()) {
        if ("immediatePendingResult".equals(m.getName()) && m.getParameterCount() == 1) {
          Class<?> param = m.getParameterTypes()[0];
          if (param.isAssignableFrom(baseResultClass) || param.isInstance(mediaResult)) {
            m.setAccessible(true);
            return m.invoke(null, mediaResult);
          }
        }
      }
      return null;
    } catch (ReflectiveOperationException | RuntimeException ignored) {
      return null;
    }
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
