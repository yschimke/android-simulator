package ee.schimke.composeai.simulator.gms.scanner;

import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.util.concurrent.Executor;

/**
 * Reflection bridge for Play services {@code Task}, {@code TaskCompletionSource}, {@code Tasks},
 * and ML Kit {@code MlKitException} loaded from the app's class loader.
 */
final class GmsScannerTasks {

  /** {@code MlKitException.INTERNAL}. */
  static final int MLKIT_INTERNAL = 13;

  /** {@code MlKitException.UNAVAILABLE}. */
  static final int MLKIT_UNAVAILABLE = 14;

  /** {@code MlKitException.CODE_SCANNER_UNAVAILABLE}. */
  static final int MLKIT_CODE_SCANNER_UNAVAILABLE = 200;

  private GmsScannerTasks() {}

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

  static Object canceledTask(ClassLoader loader) {
    try {
      return Class.forName("com.google.android.gms.tasks.Tasks", false, loader)
          .getMethod("forCanceled")
          .invoke(null);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("Play services Tasks.forCanceled failed", e);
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

  static Exception mlKitException(ClassLoader loader, String message, int errorCode) {
    try {
      Constructor<?> ctor =
          Class.forName("com.google.mlkit.common.MlKitException", false, loader)
              .getDeclaredConstructor(String.class, int.class);
      ctor.setAccessible(true);
      return (Exception) ctor.newInstance(message, errorCode);
    } catch (ReflectiveOperationException e) {
      return new IllegalStateException("MlKitException(" + errorCode + "): " + message);
    }
  }

  static Exception playServicesError(ClassLoader loader, int errorCode) {
    int status = PlayServices.status(0);
    if (status == PlayServices.SUCCESS) return null;
    return mlKitException(loader, "Play Services unavailable (" + status + ")", errorCode);
  }
}
