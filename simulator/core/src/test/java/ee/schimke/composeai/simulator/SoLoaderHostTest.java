package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.facebook.react.soloader.OpenSourceMergedSoMapping;
import com.facebook.soloader.ExternalSoMapping;
import com.facebook.soloader.SoLoader;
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
