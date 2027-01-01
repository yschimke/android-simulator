package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.aglose.LazyDexClassProvider;
import ee.schimke.composeai.simulator.hotswap.HotSwap;
import ee.schimke.composeai.simulator.inspect.NavigationHook;
import ee.schimke.composeai.simulator.net.OkHttpHook;
import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.MalformedURLException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import javax.annotation.Priority;
import javax.inject.Named;
import org.robolectric.internal.bytecode.ClassInstrumentor;
import org.robolectric.internal.bytecode.InstrumentationConfiguration;
import org.robolectric.internal.bytecode.ResourceProvider;
import org.robolectric.internal.bytecode.UrlResourceProvider;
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
 * inspector ({@link OkHttpHook}); every other class, and every other OkHttp, as the APK has it. In
 * a launch with the ELF loader, the app's library loads go through it ({@link LoadLibraryHook}).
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

  private volatile LazyDexClassProvider lazyDex;
  /** A live reload's classes, which come before the APK's own: see {@link #appClassBytes}. */
  private volatile OverlayDirs overlays = OverlayDirs.NONE;
  private final InstrumentationConfiguration instrumentationConfig;

  public SimulatorSandboxClassLoader(
      InstrumentationConfiguration config,
      @Named("runtimeSdk") Sdk runtimeSdk,
      ClassInstrumentor classInstrumentor,
      JarCollection jarCollection) {
    super(config, runtimeSdk, classInstrumentor, jarCollection);
    this.instrumentationConfig = config;
    if (LazyDexClassProvider.enabled() && jarCollection != null) {
      initLazyDexFromUrls(jarCollection.getUrls());
    }
    preferApkOverSdkLibraries(jarCollection);
    HotSwap.register(this, config);
  }

  private void initLazyDexFromUrls(URL[] urls) {
    if (urls == null) return;
    if (!LazyDexClassProvider.explicitlyEnabled()) {
      for (URL url : urls) {
        if (url != null && url.getPath() != null && url.getPath().endsWith(".jar")) {
          return;
        }
      }
    }
    for (URL url : urls) {
      if (url != null && url.getPath() != null && url.getPath().endsWith(".apk")) {
        overlays = OverlayDirs.of(urls);
        try {
          initLazyDex(Path.of(url.toURI()));
          return;
        } catch (URISyntaxException e) {
          throw new IllegalStateException("cannot resolve APK path from " + url, e);
        }
      }
    }
  }

  private void initLazyDex(Path apk) {
    try {
      LazyDexClassProvider provider =
          LazyDexClassProvider.open(apk, SimulatorSandboxClassLoader.class.getClassLoader());
      this.lazyDex = provider;
      Runtime.getRuntime()
          .addShutdownHook(
              new Thread(
                  () -> {
                    provider.flushCache();
                    System.err.println(
                        "android-simulator: dex-translator: " + provider.statsJson());
                  },
                  "dex-translator-stats"));
    } catch (IOException e) {
      throw new IllegalStateException("cannot open APK for lazy DEX translation: " + apk, e);
    }
  }

  /** JSON summary of lazy DEX translation stats, or null when lazy DEX is not active. */
  public String dexStatsJson() {
    LazyDexClassProvider provider = lazyDex;
    return provider != null ? provider.statsJson() : null;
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
   * {@link #APK_FIRST} class the APK has, it answers nothing and the APK's copy is read. When an
   * offline-flattened framework jar ({@code composeai.simulator.flatFrameworkJar}) is active,
   * framework {@code .class} entries are served from it while compiled resources stay on the
   * untouched {@code android-all-instrumented} jar.
   */
  private void preferApkOverSdkLibraries(JarCollection jarCollection) {
    try {
      java.lang.reflect.Field field =
          org.robolectric.internal.bytecode.SandboxClassLoader.class.getDeclaredField(
              "resourceProvider");
      field.setAccessible(true);
      ResourceProvider sdk = (ResourceProvider) field.get(this);
      if (sdk == null) return;
      sdkResources = sdk;
      ResourceProvider flat = openFlatFramework(jarCollection);
      flatResources = flat;
      field.set(
          this,
          new ResourceProvider() {
            @Override
            public URL getResource(String name) {
              if (apkFirst(name) && apkHas(name)) return null;
              if (flat != null && name.endsWith(".class")) {
                URL u = flat.getResource(name);
                if (u != null) return u;
              }
              return sdk.getResource(name);
            }

            @Override
            public InputStream getResourceAsStream(String name) {
              if (apkFirst(name) && apkHas(name)) return null;
              if (flat != null && name.endsWith(".class")) {
                InputStream in = flat.getResourceAsStream(name);
                if (in != null) return in;
              }
              return sdk.getResourceAsStream(name);
            }

            @Override
            public void close() throws IOException {
              try {
                if (flat != null) flat.close();
              } finally {
                sdk.close();
              }
            }
          });
    } catch (ReflectiveOperationException | RuntimeException e) {
      System.err.println("android-simulator: the APK's own libraries cannot take precedence: " + e);
    }
  }

  private ResourceProvider flatResources;

  private static ResourceProvider openFlatFramework(JarCollection jarCollection) {
    String disabledProp = System.getProperty("composeai.simulator.flatFramework");
    String disabledEnv = System.getenv("ANDROID_SIMULATOR_FLAT_FRAMEWORK");
    if ("false".equalsIgnoreCase(disabledProp)
        || "0".equals(disabledProp)
        || "off".equalsIgnoreCase(disabledProp)
        || "false".equalsIgnoreCase(disabledEnv)
        || "0".equals(disabledEnv)
        || "off".equalsIgnoreCase(disabledEnv)) {
      return null;
    }
    if (hasBundledPluginShadows(jarCollection)) {
      return null;
    }
    String path = System.getProperty("composeai.simulator.flatFrameworkJar");
    if (path == null || path.isBlank()) return null;
    File jar = new File(path);
    if (!jar.isFile()) return null;
    try {
      return new UrlResourceProvider(jar.toURI().toURL());
    } catch (MalformedURLException e) {
      System.err.println("android-simulator: ignoring flat framework jar " + path + ": " + e);
      return null;
    }
  }

  /**
   * Whether the APK or extra jars carry a {@code SimulatorPlugin} or Robolectric {@code
   * ShadowProvider} service entry: such launches may add shadows that the offline-flattened
   * framework jar was not built against, so they fall back to the untouched framework jar.
   */
  private static boolean hasBundledPluginShadows(JarCollection jarCollection) {
    if (jarCollection == null) return false;
    URL[] urls = jarCollection.getUrls();
    if (urls == null || urls.length == 0) return false;
    try (UrlResourceProvider provider = new UrlResourceProvider(urls)) {
      return provider.getResource(
                  "META-INF/services/ee.schimke.composeai.simulator.plugin.SimulatorPlugin")
              != null
          || provider.getResource("META-INF/services/org.robolectric.internal.ShadowProvider")
              != null;
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * Hands this loader the APK and its converted classes: a pooled simulator's sandbox was built
   * with none ({@code PooledBind}). Robolectric's {@code SimulatorClassLoader} reads the app's jars
   * through one field, set once when it is built; this replaces it, before any class of the app's
   * has been asked for, so the app's classes come from them as in any launch.
   */
  void bindApk(List<Path> jars) {
    URL[] urls = new URL[jars.size()];
    try {
      for (int i = 0; i < urls.length; i++) urls[i] = jars.get(i).toUri().toURL();
      if (LazyDexClassProvider.enabled()) {
        initLazyDexFromUrls(urls);
      }
      java.lang.reflect.Field field =
          org.robolectric.simulator.SimulatorClassLoader.class.getDeclaredField("extraClassLoader");
      field.setAccessible(true);
      field.set(this, new UrlResourceProvider(urls));
    } catch (ReflectiveOperationException | MalformedURLException e) {
      throw new IllegalStateException("cannot bind the app's jars to the sandbox: " + e, e);
    }
  }

  /**
   * An app's native library from the directories {@code java.library.path} names now. The JVM
   * reads that property once, when it starts; a pooled simulator learns the app's libraries only
   * when its app is bound, and sets the property then. For any other launch the property is what
   * the JVM read, and this finds what it would have. Else the APK's own, in a launch with the ELF
   * loader: Unity's player asks the app's class loader where {@code libil2cpp.so} is, and opens it.
   */
  @Override
  protected String findLibrary(String libname) {
    String found = libraryIn(System.getProperty("java.library.path", ""), libname);
    if (found == null) found = super.findLibrary(libname);
    if (found != null || !ElfLibraries.active()) return found;
    File own = new File(ElfLibraries.libraryDir(), ElfLibraries.mapLibraryName(libname));
    return own.isFile() ? own.getAbsolutePath() : null;
  }

  /** [libname]'s file in the first directory of [path] that has it, or null. */
  static String libraryIn(String path, String libname) {
    String fileName = System.mapLibraryName(libname);
    for (String dir : path.split(File.pathSeparator)) {
      if (dir.isEmpty()) continue;
      File library = new File(dir, fileName);
      if (library.isFile()) return library.getAbsolutePath();
    }
    return null;
  }

  /** The classes read from the APK: never preloaded into a pooled simulator. */
  private final Set<String> fromApk = ConcurrentHashMap.newKeySet();

  static {
    // The app's own cleartext requests meet its network security config; the simulator's do not.
    ee.schimke.composeai.simulator.net.CleartextGate.appCode(
        type ->
            type.getClassLoader() instanceof SimulatorSandboxClassLoader loader
                && loader.fromApk.contains(type.getName().replace('.', '/') + ".class"));
  }

  /** The simulated SDK's jar, which the sandbox reads before the APK. */
  private ResourceProvider sdkResources;

  /**
   * Whether class resource [name] comes from the same jar whatever the APK holds: the simulated
   * SDK's (read before the APK, but for {@link #APK_FIRST}), the runtime's for {@link
   * #runtimeFirst}, or Robolectric's and the simulator's own, which no app carries. Any other
   * class the runtime served here was the runtime's only because this APK had none.
   */
  boolean servedAlikeForAnyApp(String name) {
    if (runtimeFirst(name)) return true;
    if (name.startsWith("org/robolectric/") || name.startsWith("ee/schimke/composeai/simulator/")) {
      return true;
    }
    return !apkFirst(name)
        && ((sdkResources != null && sdkResources.getResource(name) != null)
            || (flatResources != null && flatResources.getResource(name) != null));
  }

  /**
   * Of [names], already loaded here, those the bound APK carries and would have served in a
   * launch that started with it: a pooled simulator loaded the runtime's copy instead.
   */
  List<String> shadowedByApk(List<String> names) {
    List<String> shadowed = new ArrayList<>();
    for (String name : names) {
      String resource = name.replace('.', '/') + ".class";
      if (runtimeFirst(resource) || (!apkFirst(resource) && sdkResources != null
          && sdkResources.getResource(resource) != null)) {
        continue;
      }
      if (apkHas(resource)) shadowed.add(name);
    }
    return shadowed;
  }

  /**
   * The classes this sandbox loaded that any app's launch would load the same way: from the
   * simulated SDK or the simulator's own jars, never from the APK. A pooled simulator loads them
   * before its app is named ({@code PooledLaunch}).
   */
  List<String> appIndependentClasses() {
    List<String> names = new ArrayList<>();
    for (String name : loadedClassNames()) {
      String resource = name.replace('.', '/') + ".class";
      if (fromApk.contains(resource) || !servedAlikeForAnyApp(resource)) continue;
      names.add(name);
    }
    return names;
  }

  private List<String> loadedClassNames() {
    synchronized (defined) {
      return new ArrayList<>(defined);
    }
  }

  /** The classes this loader defined, in order; kept only to record a preload index. */
  private final java.util.LinkedHashSet<String> defined = new java.util.LinkedHashSet<>();

  private final boolean recording = System.getProperty(PooledLaunch.RECORD_PROPERTY) != null;

  @Override
  public Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
    if (testFramework(name) && !testFrameworkVisibleToApp() && askedByApk()) {
      throw new ClassNotFoundException(name);
    }
    Class<?> loaded = defineFlatClass(name, resolve);
    if (loaded == null) {
      loaded = super.loadClass(name, resolve);
    }
    if (recording && loaded.getClassLoader() == this) {
      synchronized (defined) {
        defined.add(name);
      }
    }
    return loaded;
  }

  /**
   * Defines an already-instrumented, offline-flattened framework class directly without running
   * Robolectric's {@code ClassInstrumentor} again (which would re-instrument subclasses whose
   * duplicate {@code __robo_data__} / {@code $$robo$init} was pruned by {@code FrameworkFlattener}).
   */
  private Class<?> defineFlatClass(String name, boolean resolve) {
    ResourceProvider flat = flatResources;
    if (flat == null || !instrumentationConfig.shouldAcquire(name)) return null;
    String resName = name.replace('.', '/') + ".class";
    if (runtimeFirst(resName) || (apkFirst(resName) && apkHas(resName))) return null;
    synchronized (getClassLoadingLock(name)) {
      Class<?> existing = findLoadedClass(name);
      if (existing != null) {
        if (resolve) resolveClass(existing);
        return existing;
      }
      byte[] bytes;
      try (InputStream in = flat.getResourceAsStream(resName)) {
        if (in == null) return null;
        bytes = in.readAllBytes();
      } catch (IOException e) {
        return null;
      }
      int lastDot = name.lastIndexOf('.');
      if (lastDot > 0) {
        String pkg = name.substring(0, lastDot);
        if (getDefinedPackage(pkg) == null) {
          definePackage(pkg, null, null, null, null, null, null, null);
        }
      }
      Class<?> definedClass = defineClass(name, bytes, 0, bytes.length);
      if (resolve) resolveClass(definedClass);
      return definedClass;
    }
  }

  /**
   * JUnit, which the simulator's class path carries (Robolectric's runtime, instrumentation runs)
   * and a phone's does not. Apps and libraries take a findable {@code org.junit.Test} to mean "in a
   * unit test": LeakCanary then never dumps the heap ("test class org.junit.Test was found in
   * classpath"). So a lookup from the APK's own code finds none, unless the APK carries JUnit
   * itself or this is an instrumentation run, whose test APK links against it. The simulator's own
   * code still finds it.
   */
  static boolean testFramework(String name) {
    return name.startsWith("org.junit.") || name.startsWith("junit.");
  }

  private volatile Boolean testFrameworkVisibleToApp;

  private boolean testFrameworkVisibleToApp() {
    Boolean visible = testFrameworkVisibleToApp;
    if (visible == null) {
      visible =
          System.getProperty(InstrumentationRun.PROPERTY) != null
              || apkHas("org/junit/Test.class")
              || apkHas("junit/framework/TestCase.class");
      testFrameworkVisibleToApp = visible;
    }
    return visible;
  }

  private static final StackWalker WALKER =
      StackWalker.getInstance(StackWalker.Option.RETAIN_CLASS_REFERENCE);

  /** By name: the sandbox's copy of {@link AppClasses} is the one on the stack, not this loader's. */
  private static final String APP_CLASSES = "ee.schimke.composeai.simulator.AppClasses";

  /**
   * Whether the code asking for a class is the APK's: the first frame that is not a class loader,
   * the JDK's reflection ({@code Class.forName}) or {@link AppClasses} (which the APK's own {@code
   * Class.forName} calls are rewritten to) is in a class this loader read from the APK. A symbolic
   * reference the JVM resolves has the referring method on the stack the same way.
   */
  private boolean askedByApk() {
    return WALKER.walk(
        frames ->
            frames
                .map(StackWalker.StackFrame::getDeclaringClass)
                .filter(type -> !ClassLoader.class.isAssignableFrom(type) && !jdkInternal(type))
                .findFirst()
                .map(
                    type ->
                        type.getClassLoader() == this
                            && fromApk.contains(type.getName().replace('.', '/') + ".class"))
                .orElse(false));
  }

  private static boolean jdkInternal(Class<?> type) {
    String name = type.getName();
    return name.startsWith("java.")
        || name.startsWith("jdk.")
        || name.startsWith("sun.")
        || name.equals(APP_CLASSES);
  }

  /** Whether the APK has resource [name]. */
  private boolean apkHas(String name) {
    LazyDexClassProvider dex = lazyDex;
    if (dex != null && dex.hasClass(name)) return true;
    try (InputStream in = super.getClassBytesFromAlternateClassLoader(name)) {
      return in != null;
    } catch (IOException e) {
      return false;
    }
  }

  @Override
  protected InputStream getClassBytesFromAlternateClassLoader(String classResName) {
    if (SimulatorLoopClock.wants(classResName)) return simulator(classResName);
    InputStream app = appClassBytes(classResName);
    if (app == null) return null;
    boolean wantOkHttp = OkHttpHook.wants(classResName);
    boolean wantDataStore =
        ee.schimke.composeai.simulator.net.DataStoreHook.wants(classResName);
    boolean wantNavigation = NavigationHook.wants(classResName);
    boolean wantRoom = ee.schimke.composeai.simulator.net.RoomHook.wants(classResName);
    boolean wantLoads = classResName.endsWith(".class") && LoadLibraryHook.active();
    if (!wantOkHttp && !wantDataStore && !wantNavigation && !wantRoom && !wantLoads) return app;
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
      if (wantRoom) {
        bytes = ee.schimke.composeai.simulator.net.RoomHook.rewrite(bytes);
      }
      if (wantLoads) {
        bytes = LoadLibraryHook.rewrite(bytes);
      }
      return new ByteArrayInputStream(bytes);
    } catch (IOException e) {
      return appClassBytes(classResName);
    }
  }

  /**
   * Robolectric's {@code Simulator}, its loop timed by the host's clock ({@link SimulatorLoopClock})
   * and its Swing listener dropped when headless ({@link HeadlessUi}); null to load it as is.
   */
  private static InputStream simulator(String classResName) {
    try {
      ClassLoader runtime = SimulatorSandboxClassLoader.class.getClassLoader();
      byte[] bytes = readAll(runtime.getResourceAsStream(classResName));
      if (bytes == null) return null;
      if (HeadlessUi.wants(classResName)) bytes = HeadlessUi.rewrite(bytes);
      return new ByteArrayInputStream(SimulatorLoopClock.rewrite(bytes));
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
    LazyDexClassProvider dex = lazyDex;
    if (dex != null) {
      // The translator answers for every class of the APK, so what the class path names ahead of
      // the APK's classes has to be asked first.
      byte[] overlaid = overlays.read(classResName);
      if (overlaid != null) {
        fromApk.add(classResName);
        PlatformStubs.collectReferences(overlaid, appReferences);
        return new ByteArrayInputStream(overlaid);
      }
      byte[] translated = dex.classBytes(classResName);
      if (translated != null) {
        fromApk.add(classResName);
        PlatformStubs.collectReferences(translated, appReferences);
        return new ByteArrayInputStream(translated);
      }
    }
    InputStream app = super.getClassBytesFromAlternateClassLoader(classResName);
    if (app != null) {
      fromApk.add(classResName);
      return noting(app);
    }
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
