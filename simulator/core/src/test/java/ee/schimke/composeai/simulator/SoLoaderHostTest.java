package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.facebook.react.soloader.OpenSourceMergedSoMapping;
import com.facebook.soloader.ExternalSoMapping;
import com.facebook.soloader.SoLoader;
import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class SoLoaderHostTest {

  @Before
  public void hostLibraryLoaded() {
    // The physical library every merged_* name maps to, as if already on java.library.path.
    synchronized (SoLoaderHost.LOADED) {
      SoLoaderHost.LOADED.add(Mapping.HOST_LIBRARY);
    }
    SoLoaderHost.forgetInitialized();
  }

  @After
  public void noMapping() {
    SoLoaderHost.elfLoader(null);
    SoLoader.o = null;
    SoLoader.p = null;
    synchronized (SoLoaderHost.LOADED) {
      SoLoaderHost.LOADED.remove("reactnative");
      SoLoaderHost.LOADED.remove("hermestooling");
    }
  }

  @Test
  public void aMissingLibraryIsAPlainLinkErrorNamingIt() {
    UnsatisfiedLinkError error =
        assertThrows(
            UnsatisfiedLinkError.class,
            () -> SoLoaderHost.loadLibrary("no_such_simulator_test_library", 0));
    assertTrue(error.getMessage(), error.getMessage().contains("no_such_simulator_test_library"));
  }

  @Test
  public void aFailedLoadIsTriedAgainNextTime() {
    // Not recorded as loaded: a host build provisioned later (or a retry) is still loaded.
    for (int i = 0; i < 2; i++) {
      assertThrows(
          UnsatisfiedLinkError.class,
          () -> SoLoaderHost.loadLibrary("no_such_simulator_test_library", 0));
    }
  }

  @Test
  public void readsALibrarysNeededLibraries() throws Exception {
    // The JDK's own libjava needs libjvm, which the dynamic linker finds by name once loaded.
    java.io.File libjava = new java.io.File(System.getProperty("java.home"), "lib/libjava.so");
    org.junit.Assume.assumeTrue(libjava.isFile());
    assertTrue(SoLoaderHost.neededLibraries(libjava).contains("libjvm.so"));
    java.io.File notElf = java.io.File.createTempFile("not-elf", ".so");
    notElf.deleteOnExit();
    assertEquals(List.of(), SoLoaderHost.neededLibraries(notElf));
  }

  @Test
  public void preloadBionicFallsBackGracefullyWhenBionicLoaderFailsToLoad() throws Exception {
    File bionicDir = java.nio.file.Files.createTempDirectory("bionic-fallback").toFile();
    File fakeLoader = new File(bionicDir, "libbionicloader.so");
    java.nio.file.Files.writeString(fakeLoader.toPath(), "not an elf shared object");
    String previous = System.getProperty(SoLoaderHost.BIONIC_DIR);
    ee.schimke.composeai.simulator.errors.ErrorReport.clear();
    SoLoaderHost.resetBionicForTest();
    try {
      System.setProperty(SoLoaderHost.BIONIC_DIR, bionicDir.getAbsolutePath());
      SoLoaderHost.preloadBionic();
      List<ee.schimke.composeai.simulator.errors.ErrorReport.Entry> entries =
          ee.schimke.composeai.simulator.errors.ErrorReport.entries();
      assertTrue(
          "expected simulator native library error, got: " + entries,
          entries.stream()
              .anyMatch(
                  e ->
                      ee.schimke.composeai.simulator.errors.ErrorReport.SIMULATOR.equals(e.source())
                          && "native library".equals(e.area())
                          && e.message().contains("libbionicloader.so")));
    } finally {
      if (previous == null) System.clearProperty(SoLoaderHost.BIONIC_DIR);
      else System.setProperty(SoLoaderHost.BIONIC_DIR, previous);
      SoLoaderHost.resetBionicForTest();
      ee.schimke.composeai.simulator.errors.ErrorReport.clear();
      fakeLoader.delete();
      bionicDir.delete();
    }
  }

  @Test
  public void aMergedLibrarysInitializerRunsOncePerName() throws Exception {
    Mapping mapping = new Mapping();
    SoLoader.o = mapping;
    ExecutorService pool = Executors.newFixedThreadPool(8);
    CountDownLatch start = new CountDownLatch(1);
    List<Future<Boolean>> loads = new ArrayList<>();
    for (int i = 0; i < 16; i++) {
      String name = i % 2 == 0 ? "merged_one" : "merged_two";
      loads.add(
          pool.submit(
              () -> {
                start.await();
                return SoLoaderHost.loadLibrary(name, 0);
              }));
    }
    start.countDown();
    int did = 0;
    for (Future<Boolean> load : loads) if (load.get(30, TimeUnit.SECONDS)) did++;
    pool.shutdown();

    assertEquals(2, did);
    List<String> calls = new ArrayList<>(mapping.initialized);
    Collections.sort(calls);
    assertEquals(List.of("merged_one", "merged_two"), calls);
    assertFalse(SoLoaderHost.loadLibrary("merged_one", 0));
  }

  @Test
  public void aFailedInitializerIsRunAgainNextTime() {
    Mapping mapping = new Mapping();
    mapping.failures = 1;
    SoLoader.o = mapping;
    assertThrows(IllegalStateException.class, () -> SoLoaderHost.loadLibrary("merged_flaky", 0));
    assertTrue(SoLoaderHost.loadLibrary("merged_flaky", 0));
    assertFalse(SoLoaderHost.loadLibrary("merged_flaky", 0));
    assertEquals(List.of("merged_flaky", "merged_flaky"), mapping.initialized);
  }

  @Test
  public void everyNameMergedIntoALibraryIsInitializedWithTheFirst() {
    // React Native's NativeMap and NativeArray each ask for reactnativejni_common from their
    // <clinit>, on whichever thread first touches them; run lazily, the UI and JS threads raced.
    MergedMapping mapping = new MergedMapping();
    SoLoader.o = mapping;
    assertTrue(SoLoaderHost.loadLibrary("eager_featureflags", 0));
    assertEquals(
        List.of("eager_featureflags", "eager_common", "eager_jni"), mapping.initialized);
    // Already run: the names asked for later load nothing more.
    assertFalse(SoLoaderHost.loadLibrary("eager_common", 0));
    assertFalse(SoLoaderHost.loadLibrary("eager_jni", 0));
    assertEquals(3, mapping.initialized.size());
  }

  @Test
  public void anInitializerThatLoadsAnotherNameIsNotRunAgainBySweep() {
    MergedMapping mapping = new MergedMapping();
    // eager_featureflags' JNI_OnLoad asks for eager_common, whose first ask starts the sweep.
    mapping.loads = "eager_common";
    SoLoader.o = mapping;
    assertTrue(SoLoaderHost.loadLibrary("eager_featureflags", 0));
    assertEquals(
        List.of("eager_featureflags", "eager_common", "eager_jni"), mapping.initialized);
  }

  @Test
  public void aMergedNameThatCannotInitializeYetIsLeftForItsOwnAsk() {
    MergedMapping mapping = new MergedMapping();
    mapping.missing = "eager_jni"; // As jsinspector: in the mapping, not in the host build.
    SoLoader.o = mapping;
    assertTrue(SoLoaderHost.loadLibrary("eager_featureflags", 0));
    assertEquals(List.of("eager_featureflags", "eager_common"), mapping.initialized);
    assertThrows(UnsatisfiedLinkError.class, () -> SoLoaderHost.loadLibrary("eager_jni", 0));
  }

  @Test
  public void theElfLoaderLoadsLibrariesAndInitializesNamesAsTheyAreAskedFor() {
    synchronized (SoLoaderHost.LOADED) {
      SoLoaderHost.LOADED.remove(Mapping.HOST_LIBRARY);
    }
    List<String> loaded = new ArrayList<>();
    SoLoaderHost.elfLoader(loaded::add);
    MergedMapping mapping = new MergedMapping();
    SoLoader.o = mapping;
    assertTrue(SoLoaderHost.loadLibrary("eager_featureflags", 0));
    assertEquals(List.of("eager_featureflags"), mapping.initialized);
    assertTrue(SoLoaderHost.loadLibrary("eager_common", 0));
    assertEquals(List.of("eager_featureflags", "eager_common"), mapping.initialized);
    assertEquals(List.of(Mapping.HOST_LIBRARY), loaded);
  }

  @Test
  public void aMappingWhoseInterfaceR8RemovedStillMapsReactNativesNames() {
    // LNReader 2.1.5: SoLoader's field is the mapping class itself, mapLibName inlined away, so
    // react_featureflagsjni was asked for by its own name and failed to link.
    OpenSourceMergedSoMapping mapping = new OpenSourceMergedSoMapping();
    SoLoaderHost.Mapping collapsed = SoLoaderHost.collapsedMapping(mapping);
    assertEquals("reactnative", collapsed.mapName.apply("react_featureflagsjni"));
    assertEquals("reactnative", collapsed.mapName.apply("yoga"));
    assertEquals("hermestooling", collapsed.mapName.apply("hermes_executor"));
    assertEquals("reactnative", collapsed.mapName.apply("reactnative"));
    assertEquals("hermestooling", collapsed.mapName.apply("hermestooling"));
    assertEquals("fbjni", collapsed.mapName.apply("fbjni"));

    synchronized (SoLoaderHost.LOADED) {
      SoLoaderHost.LOADED.add("reactnative");
    }
    SoLoader.p = mapping;
    assertTrue(SoLoaderHost.loadLibrary("react_featureflagsjni", 0));
    // The name asked for first, then the rest merged into reactnative; none of hermestooling's.
    assertEquals(
        List.of("react_featureflagsjni", "reactnativejni", "yoga"), mapping.initialized);
    assertFalse(SoLoaderHost.loadLibrary("yoga", 0));
  }

  @Test
  public void aLinkedDependencyRunsItsJniOnLoadOnlyWhenAskedForByName() throws Exception {
    // libworklets.so's JNI_OnLoad, run as libgesturehandler.so's dependency on React Native's JS
    // thread, initialized WorkletsModule there before it had registered AndroidUIScheduler's
    // natives: the native-modules thread, waiting on that class, called initHybrid() unlinked.
    // Android's linker loads a DT_NEEDED library without its JNI_OnLoad; so does this.
    // ELF, GNU ld's flags and the JDK's include/linux: a Linux host's, as the bionic route is.
    org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Linux"));
    File dir = java.nio.file.Files.createTempDirectory("soloader-dependency").toFile();
    File linked = testLibrary(dir, "linked");
    File unlinked = testLibrary(dir, "unlinked");
    File user = new File(dir, "libsimulator_test_user.so");
    org.junit.Assume.assumeTrue(
        compile(
            // Its own JNI_OnLoad, as libgesturehandler.so has: without one it would borrow linked's.
            "int JNI_OnLoad(void* vm, void* reserved) { return 0x00010006; }\n",
            "-L" + dir,
            "-Wl,--no-as-needed",
            "-lsimulator_test_linked",
            "-lsimulator_test_unlinked",
            "-o",
            user.getPath()));
    assertTrue(SoLoaderHost.neededLibraries(user).contains(linked.getName()));

    String path = System.getProperty("java.library.path");
    System.setProperty("java.library.path", dir.getPath());
    synchronized (SoLoaderHost.LOADED) {
      try {
        // As the bionic route's deepBind leaves it: linked, its JNI_OnLoad not run.
        SoLoaderHost.BOUND.add(linked.getCanonicalPath());
        SoLoaderHost.loadDependencies(user, new java.util.HashSet<>());
      } finally {
        SoLoaderHost.BOUND.remove(linked.getCanonicalPath());
        System.setProperty("java.library.path", path);
      }
    }
    assertEquals("linked: loaded as a dependency, no JNI_OnLoad", 0, OnLoadCount.linked);
    // A host build that is not linked yet is still loaded, for the linker to find by name.
    assertEquals(1, OnLoadCount.unlinked);
    // Asked for by name, it runs then, once.
    System.load(linked.getPath());
    assertEquals(1, OnLoadCount.linked);
  }

  @Test
  public void aLibraryWithNoJniOnLoadLoadsTheDependencyWhoseItWouldRun() throws Exception {
    // libhermes.so has none, so the JVM ran libfbjni.so's as its own, which loads "fbjni" from
    // inside itself: the JVM, not knowing that library was loading, ran it again (Status).
    org.junit.Assume.assumeTrue(System.getProperty("os.name").startsWith("Linux"));
    File dir = java.nio.file.Files.createTempDirectory("soloader-borrowed").toFile();
    File owner = testLibrary(dir, "borrowed");
    File middle = plainLibrary(dir, "middle", owner);
    File user = plainLibrary(dir, "user", middle);
    assertTrue(SoLoaderHost.definesOnLoad(owner));
    assertFalse(SoLoaderHost.definesOnLoad(user));

    String path = System.getProperty("java.library.path");
    System.setProperty("java.library.path", dir.getPath());
    List<String> bound = List.of(owner.getCanonicalPath(), middle.getCanonicalPath());
    synchronized (SoLoaderHost.LOADED) {
      try {
        assertEquals("nothing linked: the host route", null, SoLoaderHost.borrowedOnLoad(user));
        SoLoaderHost.BOUND.addAll(bound);
        assertEquals(owner, SoLoaderHost.borrowedOnLoad(user));
        assertEquals("its own is run", null, SoLoaderHost.borrowedOnLoad(owner));
        SoLoaderHost.loadDependencies(user, new java.util.HashSet<>());
      } finally {
        SoLoaderHost.BOUND.removeAll(bound);
        System.setProperty("java.library.path", path);
      }
    }
    assertEquals("loaded under its own name, before the user", 1, OnLoadCount.borrowed);
    System.load(owner.getPath());
    assertEquals(1, OnLoadCount.borrowed);
  }

  /** lib<name>.so in [dir], which needs [dependency] and has no JNI_OnLoad. */
  private static File plainLibrary(File dir, String name, File dependency) throws Exception {
    File library = new File(dir, "libsimulator_test_" + name + ".so");
    String needed = dependency.getName();
    org.junit.Assume.assumeTrue(
        compile(
            "int simulator_test_" + name + "(void) { return 0; }\n",
            "-L" + dir,
            "-Wl,--no-as-needed",
            "-Wl,-rpath-link," + dir,
            "-l" + needed.substring(3, needed.length() - 3),
            "-o",
            library.getPath()));
    return library;
  }

  /** lib<name>.so in [dir], whose JNI_OnLoad counts its runs in OnLoadCount.<name>. */
  private static File testLibrary(File dir, String name) throws Exception {
    File library = new File(dir, "libsimulator_test_" + name + ".so");
    String javaHome = System.getProperty("java.home");
    org.junit.Assume.assumeTrue(
        compile(
            "#include <jni.h>\n"
                + "JNIEXPORT jint JNICALL JNI_OnLoad(JavaVM* vm, void* reserved) {\n"
                + "  JNIEnv* env;\n"
                + "  (*vm)->GetEnv(vm, (void**)&env, JNI_VERSION_1_6);\n"
                + "  jclass c = (*env)->FindClass(env, \""
                + OnLoadCount.class.getName().replace('.', '/')
                + "\");\n"
                + "  jfieldID f = (*env)->GetStaticFieldID(env, c, \""
                + name
                + "\", \"I\");\n"
                + "  (*env)->SetStaticIntField(\n"
                + "      env, c, f, (*env)->GetStaticIntField(env, c, f) + 1);\n"
                + "  return JNI_VERSION_1_6;\n"
                + "}\n",
            "-I" + javaHome + "/include",
            "-I" + javaHome + "/include/linux",
            "-o",
            library.getPath()));
    return library;
  }

  /** What the test library's JNI_OnLoad counts its runs in. */
  public static final class OnLoadCount {
    public static int linked;
    public static int unlinked;
    public static int borrowed;
  }

  /** Compiles [source] into a shared library with the host's C compiler; false if there is none. */
  private static boolean compile(String source, String... args) throws Exception {
    File c = File.createTempFile("simulator-test", ".c");
    c.deleteOnExit();
    java.nio.file.Files.writeString(c.toPath(), source);
    List<String> command = new ArrayList<>(List.of("cc", "-shared", "-fPIC", c.getPath()));
    command.addAll(List.of(args));
    Process process;
    try {
      process = new ProcessBuilder(command).redirectErrorStream(true).start();
    } catch (java.io.IOException e) {
      return false;
    }
    String output = new String(process.getInputStream().readAllBytes());
    assertEquals(output, 0, process.waitFor());
    return true;
  }

  @Test
  public void aClassWithoutReactNativesNativesIsNotACollapsedMapping() {
    assertEquals(null, SoLoaderHost.collapsedOnLoad(String.class));
    assertEquals(null, SoLoaderHost.collapsedOnLoad(Mapping.class));
  }

  /**
   * Like React Native's OpenSourceMergedSoMapping: jni_lib_merge's native {@code lib<name>_so()}
   * per merged name (never called here), and ones for a library of its own and for the physical
   * library itself, which are left alone.
   */
  public static final class MergedMapping implements ExternalSoMapping {
    final List<String> initialized = Collections.synchronizedList(new ArrayList<>());
    String missing;
    String loads;

    @Override
    public String mapLibName(String name) {
      return name.startsWith("eager_") ? Mapping.HOST_LIBRARY : name;
    }

    @Override
    public void invokeJniOnload(String name) {
      if (name.equals(missing)) throw new UnsatisfiedLinkError("lib" + name + "_so");
      initialized.add(name);
      if (loads != null && name.equals("eager_featureflags")) SoLoaderHost.loadLibrary(loads, 0);
    }

    public native int libeager_common_so();

    public native int libeager_jni_so();

    public native int libeager_featureflags_so();

    public native int libunmerged_so();

    public native int libsimulator_test_merged_host_so();
  }

  /** Like React Native's ExternalSoMapping: every merged_* name lives in one host library. */
  public static final class Mapping implements ExternalSoMapping {
    static final String HOST_LIBRARY = "simulator_test_merged_host";

    final List<String> initialized = Collections.synchronizedList(new ArrayList<>());
    volatile int failures;

    @Override
    public String mapLibName(String name) {
      return name.startsWith("merged_") ? HOST_LIBRARY : name;
    }

    @Override
    public void invokeJniOnload(String name) {
      initialized.add(name);
      try {
        Thread.sleep(20); // A slow initializer, so concurrent callers overlap if not serialized.
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
      if (failures > 0) {
        failures--;
        throw new IllegalStateException("initializer failed");
      }
    }
  }
}
