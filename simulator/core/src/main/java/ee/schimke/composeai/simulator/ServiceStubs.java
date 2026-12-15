package ee.schimke.composeai.simulator;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import java.lang.reflect.InvocationHandler;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.LongAdder;
import org.json.JSONArray;
import org.json.JSONObject;
import org.robolectric.shadows.ShadowServiceManager;
import org.robolectric.util.ReflectionHelpers;

/**
 * The {@code serviceStubs} command: the system-service calls nothing answered ({@code
 * docs/design/SIMULATOR_ERRORS.md}).
 *
 * <p>Robolectric's {@code ServiceManager} holds a binder for each system service it knows. For most
 * of them the interface behind the binder is a proxy with nothing behind it: every call returns
 * null, zero or false. A shadow of the manager class usually answers before the binder is reached.
 * Where none does, the framework's own manager code runs, calls the proxy, and carries on with the
 * default: an app that asks for its input devices is told there are none.
 *
 * <p>Each of those interfaces gets a recording proxy in front of it the first time {@code
 * ServiceManager} is asked for the service ({@link #watch}). A call the
 * original answers with a default is counted, by service, interface and method, and then made as
 * before. A call a delegate object answers is not counted. Neither is a service the simulator
 * serves itself ({@link DeviceStorage}, {@link WorldServices}, the car's): its binder is a
 * stand-in's, and is left alone.
 *
 * <p>What this does not see: a binder the framework reaches without {@code ServiceManager}
 * (Robolectric hands {@code IActivityManager} and {@code IWindowSession} out itself), and a service
 * {@code ServiceManager} does not have, whose manager is null.
 */
public final class ServiceStubs {

  /** One stubbed method, and how often it was called. */
  public record Entry(
      String service, String interfaceName, String method, String returns, long count) {}

  /** A stubbed method's count. */
  private record Counter(String service, Method method, LongAdder calls) {}

  /** For a method something answers: not counted. */
  private static final Counter ANSWERED = new Counter("", null, null);

  /** Robolectric's kinds of binder that a real object answers. */
  private static final String CONCRETE = "CONCRETE";

  private static final String DELEGATING = "DELEGATING_PROXY";

  /** The services with a recorder in front, by name. */
  private static final Set<String> wrapped = ConcurrentHashMap.newKeySet();

  private static final Map<Method, Counter> counters = new ConcurrentHashMap<>();

  private ServiceStubs() {}

  /**
   * Puts a recorder in front of [name]'s interface, if a proxy answers it: called each time {@code
   * ServiceManager} hands the service out ({@code SimulatorShadowServiceManager}), so a service
   * nobody asks for costs nothing, and one asked for again costs a look.
   */
  public static synchronized void watch(String name) {
    try {
      Map<String, ?> services =
          ReflectionHelpers.getStaticField(ShadowServiceManager.class, "binderServices");
      Object service = services.get(name);
      if (service != null && wrap(name, service)) wrapped.add(name);
      else wrapped.remove(name); // a stand-in's, perhaps since the last time
    } catch (RuntimeException | LinkageError e) {
      // A service of another API level, or one whose interface will not load: left as it was.
    }
  }

  /** The services a recorder is in front of so far, by name. */
  public static List<String> watched() {
    List<String> names = new ArrayList<>(wrapped);
    Collections.sort(names);
    return names;
  }

  private static boolean wrap(String name, Object service) {
    Object kind = ReflectionHelpers.getField(service, "binderType");
    if (kind == null || CONCRETE.equals(kind.toString())) return false;
    IBinder binder = ReflectionHelpers.callInstanceMethod(service, "getBinder");
    if (!(binder instanceof Binder local)) return false;
    String descriptor = local.getInterfaceDescriptor();
    if (descriptor == null) return false;
    IInterface original = local.queryLocalInterface(descriptor);
    if (original == null || !Proxy.isProxyClass(original.getClass())) return false;
    if (Proxy.getInvocationHandler(original) instanceof Recorder) return true;
    Object delegate =
        DELEGATING.equals(kind.toString()) ? ReflectionHelpers.getField(service, "delegate") : null;
    Class<?>[] interfaces = original.getClass().getInterfaces();
    IInterface recording =
        (IInterface)
            Proxy.newProxyInstance(
                original.getClass().getClassLoader(),
                interfaces,
                new Recorder(name, original, delegate));
    local.attachInterface(recording, descriptor);
    return true;
  }

  /** Counts the calls nothing answers, and makes every call as before. */
  private static final class Recorder implements InvocationHandler {
    private final String service;
    private final Object original;
    private final Object delegate;

    Recorder(String service, Object original, Object delegate) {
      this.service = service;
      this.original = original;
      this.delegate = delegate;
    }

    @Override
    public Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
      if (method.getDeclaringClass() == Object.class) {
        // The recorder is the interface now: it is itself, whatever the original would say.
        switch (method.getName()) {
          case "equals":
            return proxy == args[0];
          case "hashCode":
            return System.identityHashCode(proxy);
          default:
            return String.valueOf(original);
        }
      }
      Counter counter = counters.get(method);
      if (counter == null) {
        counter = stubbed(method) ? new Counter(service, method, new LongAdder()) : ANSWERED;
        Counter raced = counters.putIfAbsent(method, counter);
        if (raced != null) counter = raced;
      }
      if (counter != ANSWERED) counter.calls().increment();
      try {
        return method.invoke(original, args);
      } catch (InvocationTargetException e) {
        throw e.getCause() == null ? e : e.getCause();
      }
    }

    /** Whether nothing answers [method]: not {@code asBinder}, and not the delegate's. */
    private boolean stubbed(Method method) {
      if (method.getDeclaringClass() == IInterface.class) return false;
      if (delegate == null) return true;
      // As Robolectric's delegating proxy looks: a method the delegate's own class declares.
      try {
        delegate.getClass().getDeclaredMethod(method.getName(), method.getParameterTypes());
        return false;
      } catch (NoSuchMethodException e) {
        return true;
      }
    }
  }

  /** The stubbed methods called so far, the most called first. */
  public static List<Entry> entries() {
    List<Entry> entries = new ArrayList<>();
    for (Counter counter : counters.values()) {
      if (counter == ANSWERED) continue;
      long count = counter.calls().sum();
      if (count == 0) continue;
      Method method = counter.method();
      entries.add(
          new Entry(
              counter.service(),
              method.getDeclaringClass().getName(),
              method.getName(),
              method.getReturnType().getSimpleName(),
              count));
    }
    entries.sort(
        Comparator.comparingLong(Entry::count)
            .reversed()
            .thenComparing(Entry::interfaceName)
            .thenComparing(Entry::method));
    return entries;
  }

  /** Starts the counts again. */
  public static void clear() {
    for (Counter counter : counters.values()) {
      if (counter != ANSWERED) counter.calls().reset();
    }
  }

  static JSONObject command(JSONObject c) {
    String op = c.optString("op", "list");
    switch (op) {
      case "list":
        return report(c.optInt("max", Integer.MAX_VALUE));
      case "clear":
        clear();
        return new Protocol.Json().put("cleared", true).object();
      default:
        throw new IllegalArgumentException("serviceStubs op is list or clear, not " + op);
    }
  }

  private static JSONObject report(int max) {
    List<Entry> entries = entries();
    JSONArray list = new JSONArray();
    long calls = 0;
    int index = 0;
    for (Entry e : entries) {
      calls += e.count();
      if (index++ >= max) continue;
      list.put(
          new Protocol.Json()
              .put("service", e.service())
              .put("interface", e.interfaceName())
              .put("method", e.method())
              .put("returns", e.returns())
              .put("count", e.count())
              .object());
    }
    return new Protocol.Json()
        .put("stubs", list)
        .put("methods", entries.size())
        .put("calls", calls)
        .put("services", wrapped.size())
        .put("truncated", entries.size() > max)
        .object();
  }
}
