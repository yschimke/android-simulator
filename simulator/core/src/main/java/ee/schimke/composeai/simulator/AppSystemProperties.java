package ee.schimke.composeai.simulator;

/**
 * {@code System.getProperty} as the app's own code calls it: the host JVM's properties, except
 * {@code java.vm.version}, which is ART's.
 *
 * <p>AndroidX MultiDex decides whether the runtime loads every dex file itself from {@code
 * java.vm.version}: ART's {@code 2.1.0} is, and {@code install} returns at once. The host's
 * ({@code 21.0.5+11}) does not parse as a version, so MultiDex extracts the APK's secondary dex
 * files and patches them into the class loader's {@code pathList}, which the simulator's class
 * loader does not have: KeePassDX's {@code MultiDexApplication} failed to start. The simulator has
 * already converted every dex file into the app's classes, as ART loads them all.
 *
 * <p>{@code java.runtime.name} is ART's {@code Android Runtime}: libGDX's {@code SharedLibraryLoader}
 * decides by it whether it runs on Android, where {@code System.loadLibrary} finds the APK's own
 * libraries, or on a desktop, where it extracts {@code libgdx64.so} from its jar. Shattered Pixel
 * Dungeon found none to extract and stopped at its missing-natives screen.
 *
 * <p>{@link ApkClassConverter} rewrites the APK's calls to {@code System.getProperty} here. {@code
 * java.vm.name} stays the host's: libraries (OkHttp) choose their Android code paths by it, and the
 * simulator runs them on the JVM's.
 */
public final class AppSystemProperties {

  /** ART's {@code java.vm.version} since Android 5.0. */
  static final String ART_VM_VERSION = "2.1.0";

  /** ART's {@code java.runtime.name}. */
  static final String ART_RUNTIME_NAME = "Android Runtime";

  private AppSystemProperties() {}

  public static String getProperty(String key) {
    String art = art(key);
    return art != null ? art : System.getProperty(key);
  }

  public static String getProperty(String key, String def) {
    String art = art(key);
    return art != null ? art : System.getProperty(key, def);
  }

  /** ART's value of [key], where the app must see it rather than the host's; else null. */
  private static String art(String key) {
    if ("java.vm.version".equals(key)) return ART_VM_VERSION;
    if ("java.runtime.name".equals(key)) return ART_RUNTIME_NAME;
    return null;
  }
}
