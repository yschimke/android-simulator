package ee.schimke.composeai.simulator.play.core;

import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.Executor;

/** Reflection bridge for Play Core's {@code com.google.android.gms.tasks.Task} return values. */
final class PlayCoreTasks {

  private PlayCoreTasks() {}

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
      throw new IllegalStateException("Tasks.forResult failed", e);
    }
  }

  private static Object immediateFailure(ClassLoader loader, Exception error) {
    try {
      return Class.forName("com.google.android.gms.tasks.Tasks", false, loader)
          .getMethod("forException", Exception.class)
          .invoke(null, error);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Tasks.forException failed", e);
    }
  }

  static Exception playServicesError(ClassLoader loader) {
    int status = PlayServices.status(0);
    if (status == PlayServices.SUCCESS) return null;
    try {
      Class<?> statusClass =
          Class.forName("com.google.android.gms.common.api.Status", false, loader);
      Constructor<?> sc = statusClass.getDeclaredConstructor(int.class, String.class);
      sc.setAccessible(true);
      Object statusObj = sc.newInstance(status, "Play Services unavailable (" + status + ")");
      Constructor<?> ac =
          Class.forName("com.google.android.gms.common.api.ApiException", false, loader)
              .getDeclaredConstructor(statusClass);
      ac.setAccessible(true);
      return (Exception) ac.newInstance(statusObj);
    } catch (ReflectiveOperationException e) {
      return new IllegalStateException("Play Services unavailable (" + status + ")");
    }
  }

  static Exception installException(ClassLoader loader, int errorCode, String message) {
    try {
      Constructor<?> ctor =
          Class.forName("com.google.android.play.core.install.InstallException", false, loader)
              .getDeclaredConstructor(int.class);
      ctor.setAccessible(true);
      return (Exception) ctor.newInstance(errorCode);
    } catch (ReflectiveOperationException e) {
      return new IllegalStateException(message + " (" + errorCode + ")");
    }
  }
}
