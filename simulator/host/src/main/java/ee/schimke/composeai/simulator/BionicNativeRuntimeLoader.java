package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Locale;
import java.util.jar.JarFile;
import java.util.jar.Manifest;
import javax.annotation.Priority;
import org.robolectric.nativeruntime.DefaultNativeRuntimeLoader;

/**
 * Robolectric native-runtime loader that can serve a bionic build of {@code libandroid_runtime.so}
 * on an Android host (Termux, or another bionic userland), instead of the glibc build Robolectric's
 * {@code android-all} jar carries for Linux.
 *
 * <p>Robolectric reads its library from the {@code android-all} jar through a classpath resource,
 * and that jar has no bionic build. This loader replaces only that resource while the default
 * loader runs: the resource URL points into the bionic runtime jar named by {@link #RUNTIME_PROPERTY}
 * (or {@link #RUNTIME_ENV}), and every other resource (fonts, ICU, hyphenation data,
 * {@code build.prop}) still comes from the default class loader. Everything else — extraction,
 * caching, native registration and deferred static initializers — is {@link
 * DefaultNativeRuntimeLoader}'s own code.
 *
 * <p>Selected over {@code DefaultNativeRuntimeLoader} through Robolectric's {@code
 * NativeRuntimeLoader} service (its default has {@code @Priority(Integer.MIN_VALUE)}). When no
 * bionic runtime is configured, or the host is not bionic, or the jar has no library for the
 * simulated SDK, it delegates to {@code super.ensureLoaded()} unchanged. Loaded by the launcher as
 * an application class, it deliberately avoids referencing {@code android.os.Build}; the launcher
 * selects the jar for the launch's SDK.
 */
@Priority(0)
public final class BionicNativeRuntimeLoader extends DefaultNativeRuntimeLoader {
  /** System property naming the bionic runtime jar; set on the simulator JVM by the launcher. */
  public static final String RUNTIME_PROPERTY = "composeai.simulator.bionicRuntime";

  /** Environment variable naming the bionic runtime jar, when the property is not set. */
  public static final String RUNTIME_ENV = "ANDROID_SIMULATOR_BIONIC_RUNTIME";

  /** The classpath resource Robolectric's loader reads its native library from (SDK 35+). */
  static final String NATIVE_RESOURCE = "native/linux/aarch64/libandroid_runtime.so";

  /** Manifest attribute naming the simulated SDK the jar's library was built for. */
  public static final String SDK_ATTRIBUTE = "Bionic-Runtime-Sdk";

  /** The SDK of the library in a jar with no {@link #SDK_ATTRIBUTE}. */
  static final int DEFAULT_SDK = 36;

  public BionicNativeRuntimeLoader() {}

  @Override
  public synchronized void ensureLoaded() {
    File runtime = runtimeJar();
    if (runtime == null || !isAndroidBionicHost() || runtimeSdk(runtime) < 0) {
      super.ensureLoaded();
      return;
    }
    URL resource = nativeResource(runtime);
    if (resource == null) {
      System.err.println(
          "android-simulator: bionic runtime "
              + runtime
              + " has no "
              + NATIVE_RESOURCE
              + "; using the android-all native runtime");
      super.ensureLoaded();
      return;
    }
    Thread thread = Thread.currentThread();
    ClassLoader previous = thread.getContextClassLoader();
    ClassLoader delegate =
        previous != null ? previous : BionicNativeRuntimeLoader.class.getClassLoader();
    thread.setContextClassLoader(resourceClassLoader(delegate, NATIVE_RESOURCE, resource));
    try {
      super.ensureLoaded();
    } finally {
      thread.setContextClassLoader(previous);
    }
  }

  /** The configured bionic runtime jar: {@link #RUNTIME_PROPERTY}, else {@link #RUNTIME_ENV}. */
  static File runtimeJar() {
    String value = System.getProperty(RUNTIME_PROPERTY);
    if (value == null || value.isBlank()) value = System.getenv(RUNTIME_ENV);
    if (value == null || value.isBlank()) return null;
    return new File(value.trim()).getAbsoluteFile();
  }

  /** Whether this JVM runs on an Android bionic userland rather than glibc. */
  static boolean isAndroidBionicHost() {
    return isAndroidBionicHost(
        System.getProperty("os.name", ""),
        System.getProperty("os.arch", ""),
        System.getProperty("java.vendor", ""),
        new File("/system/bin/linker64").exists());
  }

  /** Pure form of {@link #isAndroidBionicHost()} for tests. */
  static boolean isAndroidBionicHost(
      String osName, String osArch, String vendor, boolean hasAndroidLinker) {
    String os = osName == null ? "" : osName.toLowerCase(Locale.ROOT);
    String arch = osArch == null ? "" : osArch.toLowerCase(Locale.ROOT);
    String javaVendor = vendor == null ? "" : vendor.toLowerCase(Locale.ROOT);
    if (!os.contains("linux")) return false;
    if (!arch.equals("aarch64") && !arch.equals("arm64")) return false;
    return hasAndroidLinker || javaVendor.contains("termux") || javaVendor.contains("android");
  }

  /** The SDK the bionic library in {@code jar} was built for, or -1 when it is not a readable jar. */
  static int runtimeSdk(File jar) {
    if (jar == null || !jar.isFile()) return -1;
    try (JarFile file = new JarFile(jar)) {
      Manifest manifest = file.getManifest();
      String value =
          manifest == null ? null : manifest.getMainAttributes().getValue(SDK_ATTRIBUTE);
      if (value == null || value.isBlank()) return DEFAULT_SDK;
      return Integer.parseInt(value.trim());
    } catch (IOException | NumberFormatException e) {
      return -1;
    }
  }

  /**
   * A {@code jar:file:...!/native/linux/aarch64/libandroid_runtime.so} URL for the library in
   * {@code jar}, or null when it does not contain it.
   */
  static URL nativeResource(File jar) {
    if (jar == null || !jar.isFile()) return null;
    try (JarFile file = new JarFile(jar)) {
      if (file.getEntry(NATIVE_RESOURCE) == null) return null;
    } catch (IOException e) {
      return null;
    }
    try {
      return new URL("jar:" + jar.toURI().toURL().toExternalForm() + "!/" + NATIVE_RESOURCE);
    } catch (MalformedURLException e) {
      return null;
    }
  }

  /** A context class loader that serves {@code resource} for one resource name and delegates the rest. */
  static ClassLoader resourceClassLoader(
      ClassLoader parent, String resourceName, URL resource) {
    return new NativeResourceClassLoader(parent, resourceName, resource);
  }

  private static final class NativeResourceClassLoader extends ClassLoader {
    private final String resourceName;
    private final URL resource;

    private NativeResourceClassLoader(ClassLoader parent, String resourceName, URL resource) {
      super(parent);
      this.resourceName = resourceName;
      this.resource = resource;
    }

    @Override
    public URL getResource(String name) {
      if (resourceName.equals(name)) return resource;
      return super.getResource(name);
    }

    @Override
    public InputStream getResourceAsStream(String name) {
      if (resourceName.equals(name)) {
        try {
          return resource.openStream();
        } catch (IOException e) {
          return null;
        }
      }
      return super.getResourceAsStream(name);
    }
  }
}
