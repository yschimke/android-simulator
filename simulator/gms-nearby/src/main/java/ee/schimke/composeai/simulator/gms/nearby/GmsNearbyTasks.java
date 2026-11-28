package ee.schimke.composeai.simulator.gms.nearby;

import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.Executor;

/**
 * Reflection bridge for Play services' {@code Task}, {@code TaskCompletionSource}, {@code Status},
 * and {@code ApiException} loaded from the app's class loader.
 */
final class GmsNearbyTasks {

  static final int STATUS_OK = 0;
  static final int STATUS_ERROR = 13;
  static final int STATUS_ALREADY_ADVERTISING = 8001;
  static final int STATUS_ALREADY_DISCOVERING = 8002;
  static final int STATUS_ALREADY_CONNECTED_TO_ENDPOINT = 8003;
  static final int STATUS_CONNECTION_REJECTED = 8004;
  static final int STATUS_NOT_CONNECTED_TO_ENDPOINT = 8005;
  static final int STATUS_OUT_OF_ORDER_API_CALL = 8009;
  static final int STATUS_ENDPOINT_UNKNOWN = 8011;

  private GmsNearbyTasks() {}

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

  static Object status(ClassLoader loader, int statusCode, String message)
      throws ReflectiveOperationException {
    Class<?> statusClass =
        Class.forName("com.google.android.gms.common.api.Status", false, loader);
    return newStatus(statusClass, statusCode, message);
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
