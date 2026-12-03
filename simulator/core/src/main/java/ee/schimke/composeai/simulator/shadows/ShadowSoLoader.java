package ee.schimke.composeai.simulator.shadows;

import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Set;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Facebook's SoLoader ({@code com.facebook.soloader.SoLoader}), loading through the JVM.
 *
 * <p>Under Robolectric SoLoader believes it is on Android: it opens the APK, reads each bionic
 * library's ELF dependencies and fails on {@code libdl.so} before the JVM is ever asked. React
 * Native always runs it enabled (it passes an {@code ExternalSoMapping} for its merged libraries,
 * which overrides the {@code com.facebook.soloader.enabled} manifest switch). Here every load is a
 * {@link System#loadLibrary} of the mapped name, so a host build on {@code java.library.path} (the
 * host-natives index) is what loads, and a missing one is a plain {@link UnsatisfiedLinkError}
 * naming it. A merged library's per-name {@code JNI_OnLoad} is still invoked through the mapping,
 * as SoLoader does on a device.
 */
@Implements(className = ShadowSoLoader.SO_LOADER, isInAndroidSdk = false)
public final class ShadowSoLoader {

  public static final String SO_LOADER = "com.facebook.soloader.SoLoader";

  /** Physical libraries loaded; also the lock every load holds. Package-private for tests. */
  static final Set<String> LOADED = new HashSet<>();

  /** Logical names whose merged-library {@code JNI_OnLoad} has run. Guarded by {@link #LOADED}. */
  private static final Set<String> INITIALIZED = new HashSet<>();

  private ShadowSoLoader() {}

  @Implementation
  protected static boolean loadLibrary(String shortName) {
    return loadLibrary(shortName, 0);
  }

  @Implementation
  protected static boolean loadLibrary(String shortName, int flags) {
    Object mapping = externalSoMapping();
    String mapped = mapping == null ? null : call(mapping, "mapLibName", shortName);
    if (mapped == null) mapped = shortName;
    boolean merged = mapping != null && !mapped.equals(shortName);
    // Held across the load and the merged library's initializer, as SoLoader holds its own:
    // another thread asking for the same library waits for it (and its JNI_OnLoad) to finish, or
    // to fail and be tried again, rather than returning while it is still loading. The lock is
    // reentrant, so a JNI_OnLoad that loads another library on the same thread is fine.
    synchronized (LOADED) {
      boolean first = !LOADED.contains(mapped);
      if (first) {
        System.loadLibrary(mapped);
        LOADED.add(mapped);
      }
      // A merged library's per-name JNI_OnLoad runs once per logical name, and is recorded only
      // when it succeeds, as SoLoader records it.
      if (merged && !INITIALIZED.contains(shortName)) {
        call(mapping, "invokeJniOnload", shortName);
        INITIALIZED.add(shortName);
        return true;
      }
      return first;
    }
  }

  /** SoLoader's {@code externalSoMapping}, read from the app's own class, or null. */
  private static Object externalSoMapping() {
    try {
      Class<?> soLoader =
          Class.forName(SO_LOADER, false, Thread.currentThread().getContextClassLoader());
      Field field = soLoader.getDeclaredField("externalSoMapping");
      field.setAccessible(true);
      return field.get(null);
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  private static String call(Object mapping, String method, String name) {
    try {
      Method m = mapping.getClass().getMethod(method, String.class);
      m.setAccessible(true);
      Object result = m.invoke(mapping, name);
      return result instanceof String ? (String) result : null;
    } catch (InvocationTargetException e) {
      Throwable cause = e.getCause();
      if (cause instanceof Error) throw (Error) cause;
      if (cause instanceof RuntimeException) throw (RuntimeException) cause;
      throw new IllegalStateException(cause);
    } catch (ReflectiveOperationException e) {
      return null;
    }
  }
}
