package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.hotswap.HotSwap;
import ee.schimke.composeai.simulator.inspect.NavigationHook;
import ee.schimke.composeai.simulator.net.OkHttpHook;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URL;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Priority;
import javax.inject.Named;
import org.robolectric.internal.bytecode.ClassInstrumentor;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;
import org.robolectric.internal.bytecode.ResourceProvider;
import org.robolectric.pluginapi.Sdk;
import org.robolectric.simulator.SimulatorClassLoader;

/**
 * Robolectric's simulator class loader, which serves the APK's classes ahead of the runtime
 * classpath, except for the libraries Robolectric's own sandboxed code links against.
 *
 * <p>An app that bundles an older copy of one of those would otherwise hand it to Robolectric:
 * Now in Android's Guava has no {@code ImmutableList.toImmutableList()}, and the simulator's
 * {@code ScreenUpdateHandler} died on it before the first frame. Serving Robolectric's copy to the
 * app as well is what a Robolectric unit test of that app does, with one Guava resolved for both.
 *
 * <p>It also serves the SDK's {@code android.jar} stub of a platform class the simulated SDK
 * lacks. Apps reference newer platform classes behind {@code SDK_INT} checks (OkHttp's {@code
 * Android17SocketAdapter} catches API 37's {@code InvalidEchDataException}); ART leaves such a
 * reference unresolved until it runs, where the JVM's verifier loads it up front and fails the
 * whole class. The stub satisfies the verifier, and throws "Stub!" if the guarded code ever ran.
 * A class no installed platform has either (an app built against API 37, an SDK with only {@code
 * android-36}) gets a synthesized stand-in instead ({@link PlatformStubs}), if a class this loader
 * served from the APK names it. Nothing else does: the framework itself asks for classes that do
 * not exist ({@code LayoutInflater} tries {@code android.widget.ViewStub}) and must be told so.
 *
 * <p>OkHttp 5's {@code RealCall} is served with its interceptor chain routed through the network
 * inspector ({@link OkHttpHook}); every other class, and every other OkHttp, as the APK has it.
 *
 * <p>Ranked above the simulator's own loader by {@link Priority}.
 */
@Priority(100)
public class SimulatorSandboxClassLoader extends SimulatorClassLoader {

  /**
   * Class-resource prefixes served from the runtime classpath when it has the class. Only then:
   * D8 puts its global backport synthetics in whatever package it likes, so the APK can carry a
   * {@code com/google/common/…$$ExternalSyntheticBackport…} that kotlinx.coroutines needs and
   * no Guava jar has. A release APK whose Guava R8 rewrote has it relocated out of the way instead
   * ({@link LibraryRelocation}), which reads the same list.
   */
  static final String[] RUNTIME_FIRST = LibraryRelocation.RUNTIME_FIRST;

  public SimulatorSandboxClassLoader(
      InstrumentationConfiguration config,
      @Named("runtimeSdk") Sdk runtimeSdk,
      ClassInstrumentor classInstrumentor,
      JarCollection jarCollection) {
    super(config, runtimeSdk, classInstrumentor, jarCollection);
    preferApkOverSdkLibraries();
    HotSwap.register(this, config);
  }

  /**
   * Libraries the simulated SDK's jar carries that a device keeps off an app's class path: Robolectric's
   * {@code android-all} merges the system server's and the platform tools' code into the framework's,
   * and the sandbox reads it before the APK. An app that bundles its own copy gets that copy, as on
   * a device; Gadgetbridge's R8 had merged Material's view comparator into a class named {@code
   * co.nstant.in.cbor.encoder.MapEncoder$1}, and was handed {@code android-all}'s package-private
   * class of that name instead ({@code IllegalAccessError} inflating its first screen).
   */
  static final String[] APK_FIRST = {
    "co/nstant/in/cbor/",
    "org/apache/commons/",
    "org/tukaani/",
    "org/brotli/",
    "com/github/luben/",
    "org/ccil/cowan/",
    "com/ibm/icu/",
    "com/google/security/cryptauth/",
  };

  static boolean apkFirst(String resourceName) {
    for (String prefix : APK_FIRST) {
      if (resourceName.startsWith(prefix)) return true;
    }
    return false;
  }

  /**
   * Wraps the sandbox's reader of the SDK's jar, which it asks before the APK, so that for an
   * {@link #APK_FIRST} class the APK has, it answers nothing and the APK's copy is read.
   */
  private void preferApkOverSdkLibraries() {
    try {
      java.lang.reflect.Field field =
          org.robolectric.internal.bytecode.SandboxClassLoader.class.getDeclaredField(
              "resourceProvider");
      field.setAccessible(true);
      ResourceProvider sdk = (ResourceProvider) field.get(this);
      if (sdk == null) return;
      field.set(
          this,
          new ResourceProvider() {
            @Override
            public URL getResource(String name) {
              return apkFirst(name) && apkHas(name) ? null : sdk.getResource(name);
            }

            @Override
            public InputStream getResourceAsStream(String name) {
              return apkFirst(name) && apkHas(name) ? null : sdk.getResourceAsStream(name);
            }

            @Override
            public void close() throws IOException {
              sdk.close();
            }
          });
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("android-simulator: the APK's own libraries cannot take precedence: " + e);
    }
  }

  /** Whether the APK has resource [name]. */
  private boolean apkHas(String name) {
    try (InputStream in = super.getClassBytesFromAlternateClassLoader(name)) {
      return in != null;
    } catch (IOException e) {
      return false;
    }
  }

  @Override
  protected InputStream getClassBytesFromAlternateClassLoader(String classResName) {
    if (HeadlessUi.wants(classResName)) return headlessUi(classResName);
    InputStream app = appClassBytes(classResName);
    if (app == null) return null;
    boolean wantOkHttp = OkHttpHook.wants(classResName);
    boolean wantDataStore =
        ee.schimke.composeai.simulator.net.DataStoreHook.wants(classResName);
    boolean wantNavigation = NavigationHook.wants(classResName);
    if (!wantOkHttp && !wantDataStore && !wantNavigation) return app;
    try (InputStream in = app) {
      byte[] bytes = in.readAllBytes();
      if (wantOkHttp) {
        byte[] version = readAll(appClassBytes(OkHttpHook.OKHTTP_VERSION_CLASS + ".class"));
        bytes = OkHttpHook.rewrite(bytes, version);
      }
      if (wantDataStore) {
        bytes = ee.schimke.composeai.simulator.net.DataStoreHook.rewrite(bytes);
      }
      if (wantNavigation) {
        bytes = NavigationHook.rewrite(bytes);
      }
      return new ByteArrayInputStream(bytes);
    } catch (IOException e) {
      return appClassBytes(classResName);
    }
  }

  /** Robolectric's {@code Simulator}, rewritten by {@link HeadlessUi}; null to load it as is. */
  private static InputStream headlessUi(String classResName) {
    try {
      ClassLoader runtime = SimulatorSandboxClassLoader.class.getClassLoader();
      byte[] bytes = readAll(runtime.getResourceAsStream(classResName));
      return bytes == null ? null : new ByteArrayInputStream(HeadlessUi.rewrite(bytes));
    } catch (IOException e) {
      return null;
    }
  }

  private static byte[] readAll(InputStream in) throws IOException {
    if (in == null) return null;
    try (in) {
      return in.readAllBytes();
    }
  }

  private InputStream appClassBytes(String classResName) {
    if (runtimeUrl(classResName) != null) return null;
    // A class a hot swap delivered before the app loaded it comes from that swap, not the launch.
    File swapped = HotSwap.overlayFile(classResName);
    if (swapped != null) {
      try {
        InputStream overlay = noting(new FileInputStream(swapped));
        if (overlay != null) return overlay;
      } catch (IOException e) {
        // Gone: fall back to the launch's copy.
      }
    }
    InputStream app = super.getClassBytesFromAlternateClassLoader(classResName);
    if (app != null) return noting(app);
    URL stub = platformStubUrl(classResName);
    if (stub != null) {
      try {
        return stub.openStream();
      } catch (IOException e) {
        // Unreadable: as good as absent.
      }
    }
    return synthesizedStub(classResName, appReferences);
  }

  /** The {@code android/…} classes named by the APK's classes served so far. */
  private final Set<String> appReferences = ConcurrentHashMap.newKeySet();

  /** [app], an APK class's bytes, with the platform classes it names noted on the way. */
  private InputStream noting(InputStream app) {
    try (app) {
      byte[] bytes = app.readAllBytes();
      PlatformStubs.collectReferences(bytes, appReferences);
      return new ByteArrayInputStream(bytes);
    } catch (IOException e) {
      return null;
    }
  }

  /**
   * A stand-in for platform class [classResName], which nothing has: the simulated SDK is asked
   * before this loader's own sources, and the APK and {@code android.jar} have just been. Only
   * for a class in [referenced], which the app's code names; any other stays missing.
   */
  static InputStream synthesizedStub(String classResName, Set<String> referenced) {
    if (!classResName.endsWith(".class")) return null;
    String name = classResName.substring(0, classResName.length() - ".class".length());
    if (!referenced.contains(name)) return null;
    byte[] stub = PlatformStubs.synthesize(name);
    if (stub == null) return null;
    System.err.println(
        "android-simulator: "
            + name.replace('/', '.')
            + " is in neither the simulated SDK nor an installed platform's android.jar; the app"
            + " is given an empty stand-in. Installing the platform the app compiles against"
            + " gives it the real stub.");
    return new ByteArrayInputStream(stub);
  }

  /** The sandbox also reads class bytes through here, where the simulator prefers the APK too. */
  @Override
  protected URL getResourceUrl(String name) {
    URL runtime = runtimeUrl(name);
    if (runtime != null) return runtime;
    File swapped = HotSwap.overlayFile(name);
    if (swapped != null) {
      try {
        return swapped.toURI().toURL();
      } catch (MalformedURLException e) {
        // Not expected for a file path; fall back to the launch's copy.
      }
    }
    URL url = super.getResourceUrl(name);
    return url != null ? url : platformStubUrl(name);
  }

  /** The SDK's stub of platform class [name], from {@code android.jar} on the classpath. */
  private static URL platformStubUrl(String name) {
    if (!name.startsWith("android/") || !name.endsWith(".class")) return null;
    return SimulatorSandboxClassLoader.class.getClassLoader().getResource(name);
  }

  /** The runtime classpath's copy of [name] when runtime-first and present there, else null. */
  private static URL runtimeUrl(String name) {
    if (!runtimeFirst(name)) return null;
    return SimulatorSandboxClassLoader.class.getClassLoader().getResource(name);
  }

  static boolean runtimeFirst(String classResName) {
    // Always resolve the simulator's own plugin SPI from the runtime classpath so an app that
    // accidentally bundles simulator-plugin-api into its APK cannot shadow the ServiceLoader API.
    if (classResName.startsWith("ee/schimke/composeai/simulator/plugin/")) return true;
    for (String prefix : RUNTIME_FIRST) {
      if (classResName.startsWith(prefix)) return true;
    }
    return false;
  }
}
