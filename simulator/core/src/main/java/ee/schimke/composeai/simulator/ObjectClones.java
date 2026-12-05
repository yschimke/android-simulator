package ee.schimke.composeai.simulator;

import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * {@code Object.clone()} called on an object of another class, as ART allows and HotSpot's verifier
 * does not.
 *
 * <p>R8 rebinds a call to the method's declaring class: Kotlin's {@code linkedHashSet.clone()}
 * becomes {@code invokevirtual java/lang/Object.clone()} (Fossify Commons' action mode, in every
 * Fossify app). {@code Object.clone} is protected, and the JVM lets a class call a protected
 * member of a class in another package only on a receiver of its own type: "Bad access to
 * protected data", and the whole class fails to load. {@link ApkClassConverter} rewrites such calls
 * to {@link #clone}, which runs the receiver's own {@code clone()}, as the call would on a device:
 * an array's copy, a public override's ({@code HashSet}'s), or else {@code Object}'s shallow copy,
 * and {@code CloneNotSupportedException} for a class that is not {@code Cloneable}.
 */
public final class ObjectClones {

  private ObjectClones() {}

  /** {@code target.clone()}, whatever class [target] is. */
  public static Object clone(Object target) throws CloneNotSupportedException {
    if (target == null) throw new NullPointerException();
    if (target.getClass().isArray()) return cloneArray(target);
    Method clone = publicClone(target.getClass());
    if (clone == null) clone = ObjectClone.METHOD;
    try {
      return clone.invoke(target);
    } catch (InvocationTargetException e) {
      throw ObjectClones.<RuntimeException>sneaky(e.getCause());
    } catch (IllegalAccessException e) {
      throw new IllegalStateException(e);
    }
  }

  /**
   * The receiver's public {@code clone()}, found from a public class so it can be called: every
   * JDK collection, date and calendar has one. Null for a class that only inherits {@code Object}'s.
   */
  private static Method publicClone(Class<?> type) {
    for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
      if (!Modifier.isPublic(c.getModifiers())) continue;
      try {
        Method method = c.getDeclaredMethod("clone");
        if (Modifier.isPublic(method.getModifiers())) return method;
      } catch (NoSuchMethodException e) {
        // Not declared here: further up.
      }
    }
    return null;
  }

  private static Object cloneArray(Object array) {
    if (array instanceof Object[] a) return a.clone();
    if (array instanceof int[] a) return a.clone();
    if (array instanceof long[] a) return a.clone();
    if (array instanceof byte[] a) return a.clone();
    if (array instanceof char[] a) return a.clone();
    if (array instanceof short[] a) return a.clone();
    if (array instanceof boolean[] a) return a.clone();
    if (array instanceof float[] a) return a.clone();
    return ((double[]) array).clone();
  }

  /**
   * {@code Object.clone} itself, for a class with no public override: a shallow copy of a {@code
   * Cloneable}, else {@code CloneNotSupportedException}. Needs {@code java.lang} opened, as the
   * simulator's JVM has it.
   */
  private static final class ObjectClone {
    static final Method METHOD;

    static {
      try {
        METHOD = Object.class.getDeclaredMethod("clone");
        METHOD.setAccessible(true);
      } catch (ReflectiveOperationException e) {
        throw new ExceptionInInitializerError(e);
      }
    }
  }

  @SuppressWarnings("unchecked")
  private static <T extends Throwable> T sneaky(Throwable t) throws T {
    throw (T) t;
  }
}
