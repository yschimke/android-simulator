package ee.schimke.composeai.simulator.shadows;

import java.lang.StackWalker.StackFrame;
import java.util.List;
import java.util.stream.Collectors;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * {@code dalvik.system.VMStack}'s caller lookups, which on a device ART answers from the thread's
 * stack and under Robolectric are native stubs returning {@code null}.
 *
 * <p>Libraries ask them who called: Flogger's {@code FluentLogger.forEnclosingClass()} takes the
 * logging class from {@link #getStackClass2()} whenever it answers, and otherwise (unless {@code
 * Build.FINGERPRINT} is Robolectric's) gets no name at all, so every class with a logger fails to
 * initialise: Google Calculator does at its first activity.
 *
 * <p>A frame here is a method of the app's or the platform's: Robolectric's dispatch to this
 * shadow, the JDK's internals, and the {@code $$robo$$} body an instrumented method delegates to
 * (the same method, a second frame) are not counted, so the answers are a device's.
 */
@Implements(className = SimulatorShadowVMStack.VM_STACK, isInAndroidSdk = false)
public class SimulatorShadowVMStack {

  public static final String VM_STACK = "dalvik.system.VMStack";

  private static final StackWalker WALKER =
      StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

  /** The class of the caller's caller: of the method that called the one asking. */
  @Implementation
  protected static Class<?> getStackClass1() {
    return callerClass(1);
  }

  /** The class of the caller's caller's caller. */
  @Implementation
  protected static Class<?> getStackClass2() {
    return callerClass(2);
  }

  /** The defining class loader of the caller's caller. */
  @Implementation
  protected static ClassLoader getCallingClassLoader() {
    Class<?> caller = callerClass(1);
    return caller == null ? null : caller.getClassLoader();
  }

  /**
   * The class of the method {@code depth} frames above the one that called {@code VMStack}: 0 is
   * that method itself.
   */
  static Class<?> callerClass(int depth) {
    List<Class<?>> frames = WALKER.walk(s -> callers(s.collect(Collectors.toList())));
    return depth < frames.size() ? frames.get(depth) : null;
  }

  /** The classes of the frames above the call into {@code VMStack}, a method's once. */
  static List<Class<?>> callers(List<StackFrame> stack) {
    int start = 0;
    for (int i = 0; i < stack.size(); i++) {
      if (stack.get(i).getClassName().equals(VM_STACK)) start = i + 1;
    }
    List<Class<?>> out = new java.util.ArrayList<>();
    StackFrame previous = null;
    for (StackFrame frame : stack.subList(start, stack.size())) {
      String className = frame.getClassName();
      if (isMachinery(className)) continue;
      // An instrumented method `m` runs its body as `$$robo$$..$m`, in the same class: one call.
      if (previous != null
          && previous.getDeclaringClass() == frame.getDeclaringClass()
          && previous.getMethodName().startsWith("$$robo$$")
          && previous.getMethodName().endsWith("$" + frame.getMethodName())) {
        previous = frame;
        continue;
      }
      out.add(frame.getDeclaringClass());
      previous = frame;
    }
    return out;
  }

  private static boolean isMachinery(String className) {
    return className.startsWith("org.robolectric.")
        || className.startsWith("jdk.internal.")
        || className.startsWith("java.lang.invoke.")
        || className.equals(SimulatorShadowVMStack.class.getName());
  }
}
