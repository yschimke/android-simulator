package ee.schimke.composeai.simulator;

import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import org.robolectric.interceptors.AndroidInterceptors;
import org.robolectric.internal.bytecode.Interceptor;
import org.robolectric.internal.bytecode.MethodRef;
import org.robolectric.internal.bytecode.MethodSignature;
import org.robolectric.util.Function;

/**
 * {@code System.currentTimeMillis()} in the framework as the app reads it: the wall clock.
 *
 * <p>Robolectric's interceptor answers the framework's {@code currentTimeMillis()} with its paused
 * clock's uptime, which starts at 100 ms after 1970, while the app's own code (never instrumented)
 * reads the real time. Whatever the framework stamps then disagreed with the app: a notification's
 * default {@code when} was 1970, and one the app set from its own clock showed as "in 57y" in the
 * shade, whose relative times the framework works out. On a device both are the wall clock. {@code
 * nanoTime()} stays Robolectric's: the framework times animations and input on it, in step with
 * the paused clock the simulator keeps up with real time.
 */
public final class WallTimeInterceptor extends Interceptor {
  private static final MethodHandles.Lookup LOOKUP = MethodHandles.lookup();

  private final Interceptor robolectric;

  /** Public and without arguments: Robolectric makes its own inside the sandbox, by class. */
  public WallTimeInterceptor() {
    this(new AndroidInterceptors.SystemTimeInterceptor());
  }

  private WallTimeInterceptor(Interceptor robolectric) {
    super(robolectric.getMethodRefs());
    this.robolectric = robolectric;
  }

  /** Robolectric's interceptors, this in place of its {@code System} time one. */
  static List<Interceptor> wrap(Collection<Interceptor> interceptors) {
    List<Interceptor> out = new ArrayList<>(interceptors.size());
    for (Interceptor interceptor : interceptors) {
      out.add(interceptsCurrentTimeMillis(interceptor) ? new WallTimeInterceptor() : interceptor);
    }
    return out;
  }

  private static boolean interceptsCurrentTimeMillis(Interceptor interceptor) {
    for (MethodRef ref : interceptor.getMethodRefs()) {
      if (ref.className.replace('.', '/').equals("java/lang/System") && ref.methodName.equals("currentTimeMillis")) {
        return true;
      }
    }
    return false;
  }

  @Override
  public Function<Object, Object> handle(MethodSignature signature) {
    if (signature.methodName.equals("currentTimeMillis")) {
      return (theClass, value, params) -> SimulatorClock.nowMillis();
    }
    return robolectric.handle(signature);
  }

  @Override
  public MethodHandle getMethodHandle(String methodName, MethodType type)
      throws NoSuchMethodException, IllegalAccessException {
    if (methodName.equals("currentTimeMillis")) {
      return LOOKUP.findStatic(
          SimulatorClock.class, "nowMillis", MethodType.methodType(long.class));
    }
    return robolectric.getMethodHandle(methodName, type);
  }
}
