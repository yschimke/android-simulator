package ee.schimke.composeai.simulator.inspect;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * In-sandbox registry of live Jetpack {@code DataStore} instances captured by {@link
 * ee.schimke.composeai.simulator.net.DataStoreHook}.
 *
 * <p>Records the exact {@code File -> (DataStore, Serializer, protoClass)} mapping at runtime so
 * {@link PrefsInspector} automatically knows which proto schema belongs to each {@code .pb} file
 * (even in R8-obfuscated builds) and can push live in-memory updates via {@code updateData} so
 * Compose UIs recompose immediately without restarting.
 */
public final class DataStoreRegistry {

  public record LiveEntry(
      File file,
      WeakReference<Object> dataStoreRef,
      WeakReference<Object> serializerRef,
      Class<?> valueClass) {}

  private static final Map<String, LiveEntry> BY_PATH = new ConcurrentHashMap<>();
  private static final Map<String, LiveEntry> BY_NAME = new ConcurrentHashMap<>();

  private DataStoreRegistry() {}

  /**
   * Called by ASM-instrumented {@code DataStoreFactory.create(...)} right before returning the
   * created {@code DataStore}. Never throws.
   */
  public static void onFactoryCreate(Object dataStore, Object serializer, Object produceFile) {
    if (dataStore == null || serializer == null || produceFile == null) return;
    try {
      File file = invokeProduceFile(produceFile);
      if (file == null) return;
      Class<?> valueClass = resolveValueClass(serializer);
      register(file, dataStore, serializer, valueClass);
    } catch (Throwable ignored) {
      // Never interfere with app startup.
    }
  }

  public static void register(File file, Object dataStore, Object serializer, Class<?> valueClass) {
    if (file == null) return;
    LiveEntry entry =
        new LiveEntry(
            file,
            new WeakReference<>(dataStore),
            new WeakReference<>(serializer),
            valueClass);
    BY_PATH.put(canonicalKey(file), entry);
    BY_NAME.put(file.getName(), entry);
  }

  public static LiveEntry find(File file) {
    if (file == null) return null;
    LiveEntry exact = BY_PATH.get(canonicalKey(file));
    return exact != null ? exact : BY_NAME.get(file.getName());
  }

  public static Map<String, LiveEntry> allByName() {
    return Collections.unmodifiableMap(new LinkedHashMap<>(BY_NAME));
  }

  public static void clear() {
    BY_PATH.clear();
    BY_NAME.clear();
  }

  /**
   * Pushes {@code newBytes} through the live {@code DataStore}'s {@code updateData} (if captured),
   * deserializing via the app's own {@code Serializer.readFrom(InputStream, Continuation)} so the
   * app's in-memory {@code Flow<T>} emits immediately.
   *
   * @return {@code true} if the live in-memory DataStore accepted the update, {@code false} if no
   *     live DataStore was registered or reflection could not invoke {@code updateData}.
   */
  public static boolean tryLiveUpdate(File file, byte[] newBytes) {
    LiveEntry entry = find(file);
    if (entry == null) return false;
    Object dataStore = entry.dataStoreRef.get();
    Object serializer = entry.serializerRef.get();
    if (dataStore == null || serializer == null) return false;
    try {
      ClassLoader cl = dataStore.getClass().getClassLoader();
      Class<?> continuationClass = Class.forName("kotlin.coroutines.Continuation", false, cl);
      Class<?> emptyContextClass =
          Class.forName("kotlin.coroutines.EmptyCoroutineContext", false, cl);
      Object emptyContext = emptyContextClass.getField("INSTANCE").get(null);

      // 1. Deserialize newBytes using serializer.readFrom(InputStream, Continuation)
      Object deserialized = readFromSerializer(serializer, newBytes, continuationClass, emptyContext);
      if (deserialized == null) return false;

      // 2. Call dataStore.updateData(transform: Function2<T, Continuation, Object>, Continuation)
      Class<?> function2Class = Class.forName("kotlin.jvm.functions.Function2", false, cl);
      Method updateData =
          dataStore.getClass().getMethod("updateData", function2Class, continuationClass);
      Object transform =
          Proxy.newProxyInstance(
              cl,
              new Class<?>[] {function2Class},
              (proxy, method, args) -> {
                if ("invoke".equals(method.getName())) return deserialized;
                return null;
              });
      return invokeSuspending(updateData, dataStore, new Object[] {transform}, continuationClass, emptyContext)
          != null;
    } catch (Throwable ignored) {
      return false;
    }
  }

  private static Object readFromSerializer(
      Object serializer, byte[] bytes, Class<?> continuationClass, Object emptyContext)
      throws Exception {
    Method readFrom =
        serializer.getClass().getMethod("readFrom", InputStream.class, continuationClass);
    return invokeSuspending(
        readFrom, serializer, new Object[] {new ByteArrayInputStream(bytes)}, continuationClass, emptyContext);
  }

  private static Object invokeSuspending(
      Method method,
      Object target,
      Object[] leadingArgs,
      Class<?> continuationClass,
      Object emptyContext)
      throws Exception {
    CountDownLatch latch = new CountDownLatch(1);
    AtomicReference<Object> result = new AtomicReference<>();
    Object continuation =
        Proxy.newProxyInstance(
            continuationClass.getClassLoader(),
            new Class<?>[] {continuationClass},
            (proxy, m, args) -> {
              if ("getContext".equals(m.getName())) return emptyContext;
              if ("resumeWith".equals(m.getName())) {
                result.set(args != null && args.length > 0 ? args[0] : null);
                latch.countDown();
                return null;
              }
              return null;
            });
    Object[] callArgs = new Object[leadingArgs.length + 1];
    System.arraycopy(leadingArgs, 0, callArgs, 0, leadingArgs.length);
    callArgs[leadingArgs.length] = continuation;

    Object immediate = method.invoke(target, callArgs);
    if (immediate != null
        && immediate.getClass().getName().equals("kotlin.coroutines.intrinsics.CoroutineSingletons")
        && "COROUTINE_SUSPENDED".equals(immediate.toString())) {
      if (!latch.await(2, TimeUnit.SECONDS)) return null;
      Object r = result.get();
      if (r != null && r.getClass().getName().endsWith("Result$Failure")) return null;
      return r;
    }
    return immediate;
  }

  private static File invokeProduceFile(Object produceFile) {
    try {
      Method invoke = produceFile.getClass().getMethod("invoke");
      invoke.setAccessible(true);
      Object res = invoke.invoke(produceFile);
      return res instanceof File f ? f : null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Class<?> resolveValueClass(Object serializer) {
    try {
      Method getDefault = serializer.getClass().getMethod("getDefaultValue");
      getDefault.setAccessible(true);
      Object val = getDefault.invoke(serializer);
      return val == null ? null : val.getClass();
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static String canonicalKey(File file) {
    try {
      return file.getCanonicalPath();
    } catch (IOException e) {
      return file.getAbsolutePath();
    }
  }
}
