package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;

import dev.apksim.ElfLoaderBridge;
import ee.schimke.composeai.simulator.errors.ErrorReport;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Before;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.objectweb.asm.ClassReader;
import org.objectweb.asm.ClassVisitor;
import org.objectweb.asm.MethodVisitor;
import org.objectweb.asm.Opcodes;

/**
 * An APK's own libraries in this JVM, through the ELF loader: the fixture's (src/test/elf-fixture),
 * built by the NDK for both ABIs, so a Mac runs its arm64-v8a build here and Linux its x86_64 one.
 * Skipped on a machine for which the loader is not built.
 */
public class ElfLibrariesTest {

  /** The loader is one a process, over one directory. */
  @ClassRule public static final TemporaryFolder shared = new TemporaryFolder();

  @Rule public final TemporaryFolder temp = new TemporaryFolder();

  private static final String[] LIBRARIES = {
    "libelffixture.so", "libelffixturedep.so", "libelfunserved.so", "libelfneedsunserved.so",
    "libelfopened.so", "libelfonloadfails.so", "libelfonloadthrows.so",
    "libelfcallsback.so", "libelfcalledback.so", "libelfcirclea.so", "libelfcircleb.so",
    "libelfborrows.so", "libelfcxxabi.so", "libelfcxx.so",
    "libelflibc.so",
  };

  private static File readied;

  @BeforeClass
  public static void ready() throws IOException {
    boolean mac = System.getProperty("os.name").startsWith("Mac");
    // The loaders staged are for other machines too.
    if (!System.getProperty("os.arch").equals(mac ? "aarch64" : "amd64")) return;
    String built = System.getProperty("composeai.simulator.test.elfLoader", "");
    File loader =
        new File(
            built, mac ? "macos-arm64/libelfloader.dylib" : "linux-x86_64/libelfloader.so");
    if (!loader.isFile()) return;
    File dir = shared.newFolder("elf");
    Path lib = Files.createDirectories(dir.toPath().resolve("lib"));
    Path runtime = Files.createDirectories(dir.toPath().resolve("runtime"));
    Files.copy(loader.toPath(), runtime.resolve(loader.getName()));
    for (String name : LIBRARIES) {
      String from = "/elf-fixture/" + (mac ? "arm64-v8a/" : "x86_64/") + name;
      try (InputStream in = ElfLibrariesTest.class.getResourceAsStream(from)) {
        Files.copy(in, lib.resolve(name));
      }
    }
    Files.writeString(lib.resolve(".extracted"), "");
    readied = dir;
  }

  @Before
  public void activate() {
    assumeTrue("there is no ELF loader for this machine", readied != null);
    System.setProperty(ElfLibraries.PROPERTY, readied.getPath());
  }

  @After
  public void deactivate() {
    System.clearProperty(ElfLibraries.PROPERTY);
  }

  private static void loadFixture() {
    ElfLibraries.loadLibrary("elffixture");
  }

  @Test
  public void bindsExportedFunctionsByTheirJniNames() {
    loadFixture();
    assertEquals(5, ElfFixture.add(2, 3));
    assertEquals(4, ElfFixture.size("four"));
    assertEquals(3, ElfFixture.size(new int[3]));
    assertTrue("its constructors ran", ElfFixture.constructed());
    assertEquals("a function of a library it needs", 42, ElfFixture.twice(21));
  }

  @Test
  public void aLibraryWhoseJniOnLoadFailsIsNotLoaded() {
    for (int attempt = 0; attempt < 2; attempt++) {
      UnsatisfiedLinkError error =
          assertThrows(
              UnsatisfiedLinkError.class, () -> ElfLibraries.loadLibrary("elfonloadfails"));
      assertTrue(
          error.getMessage(), error.getMessage().contains("JNI_ERR returned from JNI_OnLoad"));
    }
  }

  @Test
  public void aLibraryWhoseJniOnLoadFailsWithAnExceptionStaysUnloaded() {
    IllegalStateException first =
        assertThrows(
            IllegalStateException.class, () -> ElfLibraries.loadLibrary("elfonloadthrows"));
    assertEquals("not today", first.getMessage());
    UnsatisfiedLinkError second =
        assertThrows(
            UnsatisfiedLinkError.class, () -> ElfLibraries.loadLibrary("elfonloadthrows"));
    assertTrue(second.getMessage(), second.getMessage().contains("not today"));
  }

  @Test
  public void runsJniOnLoadOnceAndCallsWhatItRegistered() {
    loadFixture();
    loadFixture();
    ElfLibraries.load(new File(readied, "lib/libelffixture.so").getPath());
    assertEquals(1, ElfFixture.onLoadCalls());
    assertEquals(
        "1 1099511627776 3 -4 5 6 7 -8 -900 1 11 -12 1.5 2.5 last",
        ElfFixture.many(
            1, 1L << 40, 3, -4, 5, 6, 7, (byte) -8, (short) -900, true, 11, -12, 1.5f, 2.5,
            "last"));
  }

  @Test
  public void nativeCodeCallsJavaWithVariableArguments() {
    loadFixture();
    assertEquals("1 1099511627776 1.5 2.25 true -3 -300 x text 9 -10 11.5 12", ElfFixture.callBack());
  }

  @Test
  public void theCLibraryIsAndroids() throws IOException {
    loadFixture();
    assertEquals("EAGAIN, as Linux numbers it", 11, ElfFixture.errnoOfFullPipe());
    File file = new File(temp.getRoot(), "written");
    assertEquals(10, ElfFixture.writeAndStat(file.getPath()));
    assertEquals("1234512345", Files.readString(file.toPath()));
    // apksim's shim has no system properties: each is empty, ro.build.version.sdk among them.
    assertEquals("00042|ab  |1.41|1099511627776|sdk=[]", ElfFixture.format());
  }

  @Test
  public void threadsAttachAndHaveTheirOwnLocals() {
    loadFixture();
    assertEquals(70, ElfFixture.thread());
  }

  @Test
  public void refusesALibraryItCannotServeAndSaysWhatItNeeds() {
    UnsatisfiedLinkError error =
        assertThrows(UnsatisfiedLinkError.class, () -> ElfLibraries.loadLibrary("elfunserved"));
    assertTrue(error.getMessage(), error.getMessage().contains("libelfunserved.so: it uses 2 functions"));
    assertTrue(error.getMessage(), error.getMessage().contains("glClear"));
    assertTrue(error.getMessage(), error.getMessage().contains("AAudio_createStreamBuilder"));
    assertTrue(NativeCode.explain(error), NativeCode.explain(error).contains("ELF loader"));
    assertTrue(
        ErrorReport.entries().stream()
            .anyMatch(
                e -> e.area().equals("native library") && e.message().equals(error.getMessage())));
  }

  @Test
  public void refusesALibraryWhoseDependencyItCannotServe() {
    UnsatisfiedLinkError error =
        assertThrows(
            UnsatisfiedLinkError.class, () -> ElfLibraries.loadLibrary("elfneedsunserved"));
    assertTrue(
        error.getMessage(),
        error.getMessage().contains("libelfneedsunserved.so: libelfunserved.so, which it needs, uses 2"));
  }

  /** The loader would bind the dependency's call to a stub, which answers 0 or worse. */
  @Test
  public void refusesALibraryThatItsDependencyCallsBack() {
    UnsatisfiedLinkError error =
        assertThrows(UnsatisfiedLinkError.class, () -> ElfLibraries.loadLibrary("elfcalledback"));
    assertTrue(
        error.getMessage(),
        error
            .getMessage()
            .contains(
                "libelfcallsback.so, which it needs, uses 1 function of a library that the loader"
                    + " only loads after it: fixture_caller_value"));
  }

  @Test
  public void refusesLibrariesThatNeedEachOther() {
    UnsatisfiedLinkError error =
        assertThrows(UnsatisfiedLinkError.class, () -> ElfLibraries.loadLibrary("elfcirclea"));
    assertTrue(error.getMessage(), error.getMessage().contains("it needs itself, through"));
  }

  @Test
  public void refusesWhatNativeCodeOpensTheSameWay() {
    loadFixture();
    for (boolean ownThread : new boolean[] {false, true}) {
      String error = ElfFixture.open("libelfunserved.so", ownThread);
      assertTrue(error, error.contains("dlopen failed: the ELF loader refused libelfunserved.so"));
      assertTrue(error, error.contains("glClear"));
      assertNull(ElfFixture.open("libelffixturedep.so", ownThread));
      assertNull(ElfFixture.open("libelfopened.so", ownThread));
    }
  }

  /** React Native apps': Nitro's hardware buffers, Reanimated's unwinder, Status's Go. */
  @Test
  public void loadsWhatOnlyBorrowsFromAndroidAndGivesGoAFreeSlot() {
    ElfLibraries.loadLibrary("elfborrows");
    assertNull(ElfFixture.goSlot());
  }

  /** Through frames of a library that imports _Unwind_Resume, as Reanimated's do. */
  @Test
  public void exceptionsPassThroughALibraryWithoutAnUnwinder() {
    assumeTrue("x86_64 only", System.getProperty("os.arch").equals("amd64"));
    ElfLibraries.loadLibrary("elfcxx");
    // The last one is let go by the next on its thread.
    assertEquals("5050 300 0 1", ElfFixture.exceptions());
  }

  /** As the garbage collector of Unity's IL2CPP does. */
  @Test
  public void aSignalStopsAThreadUntilTheNext() {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    assertEquals("set, stopped, resumed", ElfFixture.stopsAThread());
  }

  /** SIGPWR (30), which has a handler, alone and with SIGUSR2 (12), which has none. */
  @Test
  public void aSignalWithAHandlerCanBeWaitedForInstead() {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    assertEquals("1 30 30 30 12 30 none", ElfFixture.waitsForSignals());
  }

  /** For a signal that has a handler, one that has none, and both. */
  @Test
  public void aWaitEndsForAnotherSignalsHandler() {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    assertEquals("interrupted interrupted interrupted on time same", ElfFixture.waitsAreInterrupted());
  }

  /** With the mask kept by sigsetjmp and setjmp the handler runs each time, and without it once. */
  @Test
  public void aHandlerMayBeLeftByAJump() {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    assertEquals("3 3 1, 35 77", ElfFixture.jumpsOutOfAHandler());
  }

  /** The kernel sends it, so the loader's own queue never has it. */
  @Test
  public void aTimersSignalCanBeWaitedForWithoutAHandler() {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    assertEquals("0, 50 50 50", ElfFixture.waitsForATimer());
  }

  /** By kill, sigqueue and the others, and one from before there was a handler. */
  @Test
  public void aWaitTakesASignalHoweverItWasSent() {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    assertEquals("+++++++", ElfFixture.takesWhatIsSent());
  }

  /** And its mask has what the host holds back while it runs. */
  @Test(timeout = 60_000)
  public void aSignalsHandlerMayAskForTheMaskAtAnyMoment() {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    assertEquals("right", ElfFixture.masksInAHandler());
  }

  /** For a library that has none of its own: a Rust one may be built so. */
  @Test
  public void theUnwinderIsAndroidsToo() {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    assertEquals("walked, cleaned 12", ElfFixture.unwinds());
    // It knows the libraries' frames from then on, and leaves alone what is another's: a thread that
    // ends in C++ code, and a C++ exception that passes through a C function.
    ElfLibraries.loadLibrary("elfcxx");
    assertEquals("left 0, caught 42", ElfFixture.otherUnwinders());
  }

  /** The platform's OpenGL needs the machine's libc, whose glob is not Android's. */
  @Test
  public void globIsAndroidsWithAPlatformLibraryToo() throws IOException {
    assumeTrue("Linux only", System.getProperty("os.name").equals("Linux"));
    ElfLibraries.loadLibrary("elflibc");
    // Any library that the JVM has loaded and that needs libc does for the platform's.
    try (Stream<String> maps = Files.lines(Path.of("/proc/self/maps"))) {
      String library =
          maps.filter(line -> line.endsWith("/libjava.so"))
              .map(line -> line.substring(line.indexOf('/')))
              .findFirst()
              .orElseThrow();
      ElfLoaderBridge.platform(Path.of(library));
    }
    assertEquals("0 1 1 /etc/passwd", ElfFixture.globs());
  }

  @Test
  public void aHostBuildComesFirst() throws IOException {
    // Not a library at all: the JVM's complaint about it shows that it was the one asked for.
    File host = new File(temp.getRoot(), System.mapLibraryName("elffixture"));
    Files.writeString(host.toPath(), "a host build");
    String path = System.getProperty("java.library.path");
    System.setProperty("java.library.path", temp.getRoot().getPath());
    try {
      String device = "/data/app/x/lib/" + "libelffixture.so";
      UnsatisfiedLinkError error =
          assertThrows(UnsatisfiedLinkError.class, () -> ElfLibraries.load(device));
      assertFalse(error.getMessage(), error.getMessage().contains("ELF loader"));
    } finally {
      System.setProperty("java.library.path", path);
    }
  }

  @Test
  public void aLibraryNobodyHasFailsAsTheJvmSaysIt() {
    UnsatisfiedLinkError error =
        assertThrows(UnsatisfiedLinkError.class, () -> ElfLibraries.loadLibrary("nowhere"));
    assertTrue(error.getMessage(), error.getMessage().contains("java.library.path"));
  }

  /** What the app's classes do, which the class loader rewrites. */
  static final class Loads {
    static String run(Runtime runtime) {
      System.loadLibrary("a");
      System.load("/b");
      runtime.loadLibrary("c");
      runtime.load("/d");
      return System.mapLibraryName("e") + System.lineSeparator();
    }
  }

  static final class LoadsNothing {
    static void load(String path) {
      load(path);
    }
  }

  @Test
  public void theAppsLibraryCallsAreRedirected() throws IOException {
    String target = "ee/schimke/composeai/simulator/ElfLibraries";
    List<String> calls = calls(LoadLibraryHook.rewrite(bytes(Loads.class)));
    assertTrue(calls.contains(target + ".loadLibrary(Ljava/lang/String;)V"));
    assertTrue(calls.contains(target + ".load(Ljava/lang/String;)V"));
    assertTrue(calls.contains(target + ".loadLibrary(Ljava/lang/Runtime;Ljava/lang/String;)V"));
    assertTrue(calls.contains(target + ".load(Ljava/lang/Runtime;Ljava/lang/String;)V"));
    assertTrue(calls.contains(target + ".mapLibraryName(Ljava/lang/String;)Ljava/lang/String;"));
    assertTrue(calls.contains("java/lang/System.lineSeparator()Ljava/lang/String;"));
    assertFalse(calls.toString(), calls.toString().contains("java/lang/System.load"));
    byte[] other = bytes(LoadsNothing.class);
    assertSame(other, LoadLibraryHook.rewrite(other));
  }

  private static byte[] bytes(Class<?> type) throws IOException {
    try (InputStream in =
        type.getResourceAsStream("/" + type.getName().replace('.', '/') + ".class")) {
      return in.readAllBytes();
    }
  }

  private static List<String> calls(byte[] type) {
    List<String> calls = new ArrayList<>();
    new ClassReader(type)
        .accept(
            new ClassVisitor(Opcodes.ASM9) {
              @Override
              public MethodVisitor visitMethod(
                  int access, String name, String descriptor, String signature, String[] thrown) {
                return new MethodVisitor(Opcodes.ASM9) {
                  @Override
                  public void visitMethodInsn(
                      int opcode, String owner, String method, String type, boolean isInterface) {
                    calls.add(owner + "." + method + type);
                  }
                };
              }
            },
            0);
    return calls;
  }
}
