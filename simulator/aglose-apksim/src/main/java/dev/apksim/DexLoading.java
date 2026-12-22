/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;

/** {@code ClassLoader}'s protected methods, for {@link JniNames}. */
final class DexLoading {
  static final Method FIND_LOADED;
  static final Method FIND_CLASS;

  static {
    try {
      FIND_LOADED = ClassLoader.class.getDeclaredMethod("findLoadedClass", String.class);
      FIND_CLASS = ClassLoader.class.getDeclaredMethod("findClass", String.class);
      FIND_LOADED.setAccessible(true);
      FIND_CLASS.setAccessible(true);
    } catch (ReflectiveOperationException e) {
      throw new ExceptionInInitializerError(e);
    }
  }

  private DexLoading() {}

  /** Calls one of them on [loader], throwing what it throws. */
  @SuppressWarnings("unchecked")
  static <T, X extends Throwable> T call(Method method, ClassLoader loader, Object... args)
      throws X {
    try {
      return (T) method.invoke(loader, args);
    } catch (InvocationTargetException e) {
      throw (X) e.getCause();
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }
}
