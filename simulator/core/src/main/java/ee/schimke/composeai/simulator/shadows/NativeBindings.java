package ee.schimke.composeai.simulator.shadows;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.Arrays;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Calls a framework class's native method as Robolectric's native runtime registers it: the
 * instrumented class's {@code $$robo$$<name>$nativeBinding}. A shadow that replaces a native method
 * for some calls goes on to it for the rest; {@code Shadow.directlyOn} would reach the instrumented
 * stub, which returns a default value instead.
 */
final class NativeBindings {

  private NativeBindings() {}

  private static final Map<String, Method> METHODS = new ConcurrentHashMap<>();

  static Object call(
      Object target, Class<?> owner, String name, Class<?>[] types, Object... arguments) {
    String key = owner.getName() + "#" + name + Arrays.toString(types);
    Method method =
        METHODS.computeIfAbsent(
            key,
            k -> {
              try {
                Method found =
                    owner.getDeclaredMethod("$$robo$$" + name + "$nativeBinding", types);
                found.setAccessible(true);
                return found;
              } catch (NoSuchMethodException e) {
                throw new IllegalStateException("no native binding for " + k, e);
              }
            });
    try {
      return method.invoke(target, arguments);
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException runtime) throw runtime;
      if (cause instanceof Error error) throw error;
      throw new IllegalStateException(cause);
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }
}
