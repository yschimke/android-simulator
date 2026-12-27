package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.io.RandomAccessFile;
import java.lang.reflect.Field;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.function.Consumer;
import java.util.function.Function;

/**
 * Facebook's SoLoader ({@code com.facebook.soloader.SoLoader}) loading through the JVM.
 *
 * <p>Under Robolectric SoLoader believes it is on Android: it opens the APK, reads each bionic
 * library's ELF dependencies and fails on {@code libdl.so} before the JVM is ever asked. React
 * Native always runs it enabled (its {@code ExternalSoMapping} of merged libraries overrides the
 * {@code com.facebook.soloader.enabled} manifest switch). Here every load is a {@link
 * System#loadLibrary} of the mapped name, so a host build on {@code java.library.path} (the
 * host-natives index) is what loads, and a missing one is a plain {@link UnsatisfiedLinkError}
 * naming it. A merged library's per-name {@code JNI_OnLoad} still runs through the mapping, once per
 * name, as SoLoader runs it on a device. And as SoLoader does there, a library's dependencies load
 * first: each {@code DT_NEEDED} found on {@code java.library.path} ({@link #loadDependencies}),
 * so host builds provisioned into different directories (React Native's own, once per version;
 * an app's own, per app) find each other. The APK's own libraries, on the bionic route, are all
 * linked before the first is asked for, so none is loaded again as a dependency: each one's {@code
 * JNI_OnLoad} runs when it is asked for by name, as on Android ({@link #BOUND} says why).
 *
 * <p>Two routes reach it. {@link ApkClassConverter} replaces the body of SoLoader's public static
 * {@code (String)boolean} and {@code (String, int)boolean} methods with a call to {@link
 * #loadLibrary}, which holds however R8 renamed them (a release APK's {@code loadLibrary} is
 * {@code t}, its mapping field {@code o}); and {@code ShadowSoLoader} shadows {@code loadLibrary}
 * by name, for conversions made before that rewrite. The mapping is likewise found by shape: the
 * static field whose type is an interface of exactly a {@code String -> String} method (its {@code
 * mapLibName}) and a {@code String -> void} one (its {@code invokeJniOnload}). An app whose R8
 * inlined {@code mapLibName} into SoLoader has no such interface left: its field's type is React
 * Native's {@code OpenSourceMergedSoMapping} itself, with only the {@code String -> void} method
 * and jni_lib_merge's natives ({@link #collapsedMapping}).
 */
public final class SoLoaderHost {

  public static final String SO_LOADER = "com.facebook.soloader.SoLoader";

  /** Physical libraries loaded; also the lock every load holds. Package-private for tests. */
  static final Set<String> LOADED = new HashSet<>();

  /** Logical names whose merged-library {@code JNI_OnLoad} has run. Guarded by {@link #LOADED}. */
  private static final Set<String> INITIALIZED = new HashSet<>();

  /**
   * Physical libraries whose merged names' initializers have all been run ({@link #mergedNames}).
   * Guarded by {@link #LOADED}.
   */
  private static final Set<String> ALL_INITIALIZED = new HashSet<>();

  /** Logical names whose initializer is running now, left out of the sweep. Guarded by LOADED. */
  private static final Set<String> RUNNING = new HashSet<>();

  /** Loads a library by its name in a launch with the ELF loader; null in any other. */
  private static volatile Consumer<String> elfLoader;

  private SoLoaderHost() {}

  /**
   * Has [loader] ({@code ElfLibraries.loadLibrary}) load what the app asks SoLoader for. That
   * loader links a library's dependencies itself, and its {@code FindClass} leaves a class
   * uninitialized, as ART's does: the merged names are then initialized as they are asked for, as
   * on a device, not all with the first ({@link #mergedNames}).
   */
  static void elfLoader(Consumer<String> loader) {
    elfLoader = loader;
  }

  /** Forgets which merged names have run. For tests. */
  static void forgetInitialized() {
    synchronized (LOADED) {
      INITIALIZED.clear();
      ALL_INITIALIZED.clear();
      RUNNING.clear();
    }
  }

  /** What SoLoader's {@code loadLibrary(shortName, flags)} returns: whether this call loaded it. */
  public static boolean loadLibrary(String shortName, int flags) {
    Mapping found = externalSoMapping();
    Object mapping = found == null ? null : found.target;
    Function<String, String> map = found == null ? null : found.mapName;
    Method onLoad = found == null ? null : found.onLoad;
    String mapped = map == null ? null : map.apply(shortName);
    if (mapped == null) mapped = shortName;
    boolean merged = onLoad != null && !mapped.equals(shortName);
    Consumer<String> elf = elfLoader;
    // Held across the load and the merged library's initializer, as SoLoader holds its own:
    // another thread asking for the same library waits for it (and its JNI_OnLoad) to finish, or
    // to fail and be tried again, rather than returning while it is still loading. The lock is
    // reentrant, so a JNI_OnLoad that loads another library on the same thread is fine.
    synchronized (LOADED) {
      deepBindBionic();
      boolean first = !LOADED.contains(mapped);
      if (first) {
        if (elf != null) {
          elf.accept(mapped);
        } else {
          File file = onLibraryPath(System.mapLibraryName(mapped));
          if (file != null) loadDependencies(file, new HashSet<>());
          System.loadLibrary(mapped);
        }
        LOADED.add(mapped);
      }
      // A merged library's per-name JNI_OnLoad runs once per logical name, and is recorded only
      // when it succeeds, as SoLoader records it.
      if (merged && !INITIALIZED.contains(shortName)) {
        initialize(mapping, onLoad, shortName);
        // Then every other name merged into the same library, while this is still the app's first
        // touch of it ({@link #mergedNames} says why).
        if (elf == null && ALL_INITIALIZED.add(mapped)) {
          for (String name : mergedNames(mapping, map, mapped)) {
            if (INITIALIZED.contains(name) || RUNNING.contains(name)) continue;
            try {
              initialize(mapping, onLoad, name);
            } catch (LinkageError | RuntimeException e) {
              // Not in this build of the library, or not ready yet: left for its own first ask,
              // which reports it then, if it is ever asked for.
            }
          }
        }
        return true;
      }
      return first;
    }
  }

  private static void initialize(Object mapping, Method onLoad, String name) {
    boolean outermost = RUNNING.add(name);
    try {
      call(onLoad, mapping, name);
    } finally {
      if (outermost) RUNNING.remove(name);
    }
    INITIALIZED.add(name);
  }

  /**
   * The other logical names {@code mapping} merges into the physical library {@code mapped}, by the
   * jni_lib_merge convention: each has a no-argument native {@code int lib<name>_so()} on the
   * mapping class, its {@code JNI_OnLoad}, which R8 cannot rename.
   *
   * <p>They run together when the library first loads, not lazily per name as on a device, because
   * a {@code JNI_OnLoad} here does more than it does there. On ART, {@code FindClass} does not
   * initialize a class; on HotSpot it does, so registering natives runs the {@code <clinit>} of the
   * classes registered, and React Native's (NativeMap's, NativeArray's) call back into {@code
   * ReactNativeJniCommonSoLoader.staticInit}, a lock of its own. Run lazily, reactnativejni_common
   * was first asked for by whichever thread first touched one of those classes, the UI thread's
   * {@code new WritableNativeMap()} or the JS thread's first NativeArray, and the two could
   * deadlock: each holding the lock or the class initialization the other waits for. (LNReader's CI
   * run also failed intermittently there with {@code UnsatisfiedLinkError:
   * WritableNativeMap.initHybrid()}.) The library's first load comes earlier, from the app's own
   * startup on the main thread, before either thread touches those classes.
   */
  static List<String> mergedNames(Object mapping, Function<String, String> map, String mapped) {
    List<String> names = new ArrayList<>();
    for (Method m : mapping.getClass().getDeclaredMethods()) {
      String n = m.getName();
      if (!Modifier.isNative(m.getModifiers()) || m.getParameterCount() != 0) continue;
      if (!n.startsWith("lib") || !n.endsWith("_so") || n.length() <= 6) continue;
      String name = n.substring(3, n.length() - 3);
      if (!name.equals(mapped) && mapped.equals(map.apply(name))) names.add(name);
    }
    java.util.Collections.sort(names);
    return names;
  }

  /**
   * A directory of the APK's own (bionic) libraries readied for glibc beside
   * host-natives/bionic/build.sh's stand-ins (the CLI's BionicLibraries), loaded in place of host
   * builds. Every library in it is loaded RTLD_DEEPBIND when the app starts ({@link
   * #preloadBionic}), or else before the first library is asked for (libbionicloader.so explains
   * why), so that later loads, the app's own {@code
   * System.loadLibrary} calls included, find them loaded.
   */
  public static final String BIONIC_DIR = "composeai.simulator.bionic.dir";

  /** build.sh's stand-ins: loaded before what needs them, never deep-bound themselves. */
  private static final Set<String> BIONIC_STAND_INS =
      Set.of(
          "libc.so",
          "libm.so",
          "libdl.so",
          "liblog.so",
          "libandroid.so",
          "libjnigraphics.so",
          "libz.so",
          "libstdc++.so",
          "libmediandk.so",
          "libEGL.so",
          "libGLESv2.so",
          "libGLESv3.so",
          "libOpenSLES.so",
          "libaaudio.so",
          "libnativewindow.so",
          "libbionicloader.so");

  /** Whether [fileName] is one of build.sh's stand-ins rather than one of the APK's libraries. */
  public static boolean isBionicStandIn(String fileName) {
    return BIONIC_STAND_INS.contains(fileName);
  }

  /** Links each of the APK's libraries in the bionic route's [readied] directory into [lib]:
   * the app's {@code nativeLibraryDir} (SimulatorTestEnvironment), as a device's holds them. */
  public static void linkBionicLibraries(File lib, String readied) {
    if (readied.isEmpty()) return;
    File[] libraries = new File(readied).listFiles((d, name) -> name.endsWith(".so"));
    if (libraries == null) return;
    for (File library : libraries) {
      if (isBionicStandIn(library.getName())) continue;
      java.nio.file.Path link = new File(lib, library.getName()).toPath();
      try {
        java.nio.file.Files.deleteIfExists(link);
        java.nio.file.Files.createSymbolicLink(link, library.toPath().toAbsolutePath());
      } catch (java.io.IOException | UnsupportedOperationException e) {
        System.err.println("android-simulator: could not link " + link + ": " + e);
      }
    }
  }

  private static boolean bionicBound;

  /** Loads [path] RTLD_DEEPBIND; null, or what dlopen said went wrong. */
  private static native String deepBind(String path);

  /** Native code's error report (libbionicloader.so's android_simulator_errors), for ErrorReport. */
  private static native String nativeErrors();

  /** Empties native code's error report (android_simulator_errors_clear). */
  private static native void nativeClearErrors();

  /** setenv(3) in this process, for the native code the bionic route loads. */
  private static native void setenv(String name, String value);

  /** {@code FakeServices.NATIVE_PROXY_PROPERTY}. */
  static final String NATIVE_PROXY = "composeai.simulator.nativeProxy";

  /**
   * {@code --fake-services}' proxy as native code's too, before any of the APK's libraries load:
   * libcurl (Unity's {@code UnityWebRequest}) reads {@code https_proxy} and the rest from the
   * environment, not the JVM's settings.
   */
  private static void nativeProxy() {
    String proxy = System.getProperty(NATIVE_PROXY, "");
    if (proxy.isEmpty()) return;
    try {
      for (String name : new String[] {"https_proxy", "HTTPS_PROXY", "http_proxy", "HTTP_PROXY"}) {
        setenv(name, proxy);
      }
    } catch (UnsatisfiedLinkError e) {
      ee.schimke.composeai.simulator.errors.ErrorReport.simulator(
          "native library",
          "--fake-services: libbionicloader.so has no setenv; rebuild the bionic stand-ins ("
              + e.getMessage()
              + ")");
    }
  }

  /**
   * Loads {@link #BIONIC_DIR}'s libraries now, if it is set: before the app starts, so that an app
   * which calls {@code System.loadLibrary} itself, not through SoLoader, finds them loaded. Once.
   */
  public static void preloadBionic() {
    synchronized (LOADED) {
      deepBindBionic();
    }
  }

  /** Resets bionic preload state. For tests. */
  static void resetBionicForTest() {
    synchronized (LOADED) {
      bionicBound = false;
    }
  }

  private static void deepBindBionic() {
    if (bionicBound) return;
    bionicBound = true;
    String dir = System.getProperty(BIONIC_DIR, "");
    if (dir.isEmpty()) return;
    File[] libs = new File(dir).listFiles((d, name) -> name.endsWith(".so"));
    if (libs == null) return;
    java.util.Arrays.sort(libs);
    File loader = new File(dir, "libbionicloader.so");
    try {
      System.load(loader.getAbsolutePath());
    } catch (UnsatisfiedLinkError e) {
      ee.schimke.composeai.simulator.errors.ErrorReport.simulator(
          "native library",
          "cannot load libbionicloader.so; continuing without bionic native libraries ("
              + e.getMessage()
              + ")");
      return;
    }
    ee.schimke.composeai.simulator.errors.ErrorReport.nativeSource(
        SoLoaderHost::nativeErrors, SoLoaderHost::nativeClearErrors);
    nativeProxy();
    Set<String> visited = new HashSet<>();
    for (File lib : libs) bindInOrder(lib, visited);
  }

  /**
   * Loads [library]'s dependencies in the directory before it, as {@link #loadDependencies} does:
   * the dynamic linker searches no directory of these, but takes a needed library that is already
   * loaded by its name. Stand-ins load plainly; the APK's own libraries RTLD_DEEPBIND.
   */
  private static void bindInOrder(File library, Set<String> visited) {
    if (!visited.add(library.getName())) return;
    for (String needed : neededLibraries(library)) {
      File dependency = new File(library.getParentFile(), needed);
      if (dependency.isFile()) bindInOrder(dependency, visited);
    }
    if (library.getName().equals("libbionicloader.so")) return;
    if (BIONIC_STAND_INS.contains(library.getName())) {
      // One the host cannot load (libGLESv2.so needs the host's OpenGL ES) leaves only what needs
      // it unloaded, as on a device without that library.
      try {
        System.load(library.getAbsolutePath());
      } catch (UnsatisfiedLinkError e) {
        ee.schimke.composeai.simulator.errors.ErrorReport.simulator(
            "native library", String.valueOf(e.getMessage()));
      }
      return;
    }
    String error = deepBind(library.getAbsolutePath());
    if (error != null) {
      ee.schimke.composeai.simulator.errors.ErrorReport.simulator("native library", error);
    } else {
      BOUND.add(canonicalPath(library));
    }
  }

  /**
   * The APK's libraries {@link #deepBindBionic} linked, by canonical path: loaded, and their own
   * dependencies with them, but not yet through the JVM, so no {@code JNI_OnLoad} has run. Guarded
   * by {@link #LOADED}; package-private for tests.
   *
   * <p>{@link #loadDependencies} leaves these alone, as Android's linker loads a {@code DT_NEEDED}
   * library without its {@code JNI_OnLoad}: a {@link System#load} of one only ran that early, on
   * the thread that asked for the library needing it. HotSpot's JNI {@code FindClass} initializes
   * the class it finds, where ART's does not, so a {@code JNI_OnLoad} that finds the class whose
   * {@code <clinit>} loads the library (react-native-worklets' {@code WorkletsModule}, which loads
   * {@code libworklets.so}) runs that initializer itself, on the loading thread. Its load of the
   * library is then that thread's own, so it returns at once, and the class is initialized while
   * {@code JNI_OnLoad} has not yet registered the rest of its natives. React Native's JS thread
   * loading {@code libgesturehandler.so}, which needs {@code libworklets.so}, did that, and its
   * native-modules thread, waiting on {@code WorkletsModule}, went on to call {@code
   * AndroidUIScheduler.initHybrid()} before it was registered. Asked for by its own class, the
   * library's {@code JNI_OnLoad} runs on the thread initializing that class, which no other thread
   * can use until it is done.
   */
  static final Set<String> BOUND = new HashSet<>();

  private static String canonicalPath(File file) {
    try {
      return file.getCanonicalPath();
    } catch (IOException e) {
      return file.getAbsolutePath();
    }
  }

  /** Paths loaded as some library's dependency. Guarded by {@link #LOADED}. */
  private static final Set<String> DEPENDENCIES = new HashSet<>();

  /**
   * Loads [library]'s {@code DT_NEEDED} libraries that are on {@code java.library.path}, theirs
   * first. The dynamic linker searches neither {@code java.library.path} nor another provisioned
   * directory, but takes a needed library that is already loaded by its name; one that is not on
   * the path (libc, libm) is left to it, and so is one already linked ({@link #BOUND}), unless
   * [library] would run its {@code JNI_OnLoad} as its own ({@link #borrowedOnLoad}).
   */
  static void loadDependencies(File library, Set<String> visiting) {
    if (!visiting.add(library.getAbsolutePath())) return;
    for (String needed : neededLibraries(library)) {
      File dependency = onLibraryPath(needed);
      if (dependency == null) continue;
      String path = dependency.getAbsolutePath();
      if (DEPENDENCIES.contains(path) || BOUND.contains(canonicalPath(dependency))) continue;
      loadDependencies(dependency, visiting);
      System.load(path);
      DEPENDENCIES.add(path);
    }
    File borrowed = borrowedOnLoad(library);
    if (borrowed != null) System.load(borrowed.getAbsolutePath());
  }

  /**
   * The {@link #BOUND} library whose {@code JNI_OnLoad} the JVM will run for [library], which has
   * none of its own, or null. The JVM looks it up with {@code dlsym}, which goes on to a library's
   * dependencies, breadth first. That runs it under the wrong library's name: libhermes.so has
   * none and needs libfbjni.so, whose {@code JNI_OnLoad} finds {@code ThreadScopeSupport}, whose
   * {@code <clinit>} loads "fbjni". The JVM does not know that load for its own, so it runs the
   * same {@code JNI_OnLoad} again inside itself, and libc++ aborts the process ("recursive
   * initialization", the Status app). Loaded under its own name first, the inner load returns at
   * once, and the later borrowed run finds everything initialized.
   */
  static File borrowedOnLoad(File library) {
    if (BOUND.isEmpty()) return null;
    Set<String> seen = new HashSet<>();
    java.util.ArrayDeque<File> queue = new java.util.ArrayDeque<>();
    queue.add(library);
    while (!queue.isEmpty()) {
      File next = queue.remove();
      if (!seen.add(next.getName())) continue;
      if (definesOnLoad(next)) {
        return !next.equals(library) && BOUND.contains(canonicalPath(next)) ? next : null;
      }
      for (String needed : neededLibraries(next)) {
        File dependency = onLibraryPath(needed);
        if (dependency != null) queue.add(dependency);
      }
    }
    return null;
  }

  /** Whether a 64-bit little-endian ELF library exports a {@code JNI_OnLoad} of its own. */
  static boolean definesOnLoad(File library) {
    byte[] onLoad = "JNI_OnLoad\0".getBytes(java.nio.charset.StandardCharsets.US_ASCII);
    try (RandomAccessFile raf = new RandomAccessFile(library, "r");
        FileChannel channel = raf.getChannel()) {
      ByteBuffer elf =
          channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size()).order(ByteOrder.LITTLE_ENDIAN);
      if (elf.limit() < 64 || elf.getInt(0) != 0x464c457f || elf.get(4) != 2 || elf.get(5) != 1) {
        return false;
      }
      long shoff = elf.getLong(0x28);
      int shentsize = elf.getShort(0x3a) & 0xffff;
      int shnum = elf.getShort(0x3c) & 0xffff;
      for (int i = 0; i < shnum; i++) {
        int section = (int) (shoff + (long) i * shentsize);
        if (elf.getInt(section + 4) != 11) continue; // SHT_DYNSYM
        long symbols = elf.getLong(section + 24);
        long size = elf.getLong(section + 32);
        int strings = (int) (shoff + (long) elf.getInt(section + 40) * shentsize);
        long names = elf.getLong(strings + 24);
        for (long at = symbols; at + 24 <= symbols + size; at += 24) {
          if (elf.getShort((int) at + 6) == 0) continue; // SHN_UNDEF: imported, not defined
          int name = (int) (names + (elf.getInt((int) at) & 0xffffffffL));
          int match = 0;
          while (match < onLoad.length && elf.get(name + match) == onLoad[match]) match++;
          if (match == onLoad.length) return true;
        }
        return false;
      }
    } catch (IOException | RuntimeException e) {
      // Not readable as an ELF library, as in {@link #neededLibraries}.
    }
    return false;
  }

  /** [fileName] in a {@code java.library.path} directory, or null. */
  private static File onLibraryPath(String fileName) {
    String path = System.getProperty("java.library.path", "");
    for (String dir : path.split(File.pathSeparator)) {
      if (dir.isEmpty()) continue;
      File file = new File(dir, fileName);
      if (file.isFile()) return file;
    }
    return null;
  }

  /** The {@code DT_NEEDED} names of a 64-bit little-endian ELF library; empty for anything else. */
  static List<String> neededLibraries(File library) {
    List<String> needed = new ArrayList<>();
    try (RandomAccessFile raf = new RandomAccessFile(library, "r");
        FileChannel channel = raf.getChannel()) {
      ByteBuffer elf =
          channel.map(FileChannel.MapMode.READ_ONLY, 0, channel.size()).order(ByteOrder.LITTLE_ENDIAN);
      if (elf.limit() < 64 || elf.getInt(0) != 0x464c457f || elf.get(4) != 2 || elf.get(5) != 1) {
        return needed;
      }
      long phoff = elf.getLong(0x20);
      int phentsize = elf.getShort(0x36) & 0xffff;
      int phnum = elf.getShort(0x38) & 0xffff;
      long dynamic = -1;
      List<long[]> loads = new ArrayList<>(); // {vaddr, offset, filesz}
      for (int i = 0; i < phnum; i++) {
        int at = (int) (phoff + (long) i * phentsize);
        int type = elf.getInt(at);
        if (type == 1) loads.add(new long[] {elf.getLong(at + 16), elf.getLong(at + 8), elf.getLong(at + 32)});
        if (type == 2) dynamic = elf.getLong(at + 8);
      }
      if (dynamic < 0) return needed;
      long strtab = -1;
      List<Long> names = new ArrayList<>();
      for (int at = (int) dynamic; at + 16 <= elf.limit(); at += 16) {
        long tag = elf.getLong(at);
        if (tag == 0) break;
        if (tag == 1) names.add(elf.getLong(at + 8)); // DT_NEEDED
        if (tag == 5) strtab = elf.getLong(at + 8); // DT_STRTAB, a virtual address
      }
      long strings = -1;
      for (long[] load : loads) {
        if (strtab >= load[0] && strtab < load[0] + load[2]) strings = strtab - load[0] + load[1];
      }
      if (strings < 0) return needed;
      for (long name : names) {
        StringBuilder text = new StringBuilder();
        for (int at = (int) (strings + name); at < elf.limit() && elf.get(at) != 0; at++) {
          text.append((char) elf.get(at));
        }
        needed.add(text.toString());
      }
    } catch (IOException | RuntimeException e) {
      // Not readable as an ELF library: the JVM's own load reports what is wrong with it.
    }
    return needed;
  }

  /** A mapping of logical library names to physical ones, and its per-name initializer. */
  static final class Mapping {
    final Object target;
    final Function<String, String> mapName;
    final Method onLoad;

    Mapping(Object target, Function<String, String> mapName, Method onLoad) {
      this.target = target;
      this.mapName = mapName;
      this.onLoad = onLoad;
    }
  }

  /** SoLoader's external mapping, read from the app's own class, or null. */
  private static Mapping externalSoMapping() {
    try {
      Class<?> soLoader =
          Class.forName(SO_LOADER, false, Thread.currentThread().getContextClassLoader());
      for (Field field : soLoader.getDeclaredFields()) {
        if (!Modifier.isStatic(field.getModifiers())) continue;
        Class<?> type = field.getType();
        boolean collapsed = !isMapping(type) && collapsedOnLoad(type) != null;
        if (!isMapping(type) && !collapsed) continue;
        field.setAccessible(true);
        Object value = field.get(null);
        if (value == null) continue;
        if (collapsed) return collapsedMapping(value);
        Method map = mappingMethod(value, String.class);
        return new Mapping(
            value,
            map == null ? null : name -> (String) call(map, value, name),
            mappingMethod(value, void.class));
      }
      return null;
    } catch (ReflectiveOperationException | RuntimeException e) {
      return null;
    }
  }

  /** React Native's names that jni_lib_merge puts in {@code libhermestooling.so}. */
  static final Set<String> HERMES_TOOLING =
      Set.of("hermes_executor", "hermesinstancejni", "jsijniprofiler");

  /**
   * A React Native {@code OpenSourceMergedSoMapping} whose interface R8 removed: its {@code
   * mapLibName} was inlined into SoLoader (LNReader 2.1.5's release build), so nothing is left to
   * call for a name's physical library. React Native's own table is rebuilt from the class's
   * jni_lib_merge natives instead, as that table reads: the Hermes names ({@link #HERMES_TOOLING})
   * in {@code hermestooling}, every other merged name in {@code reactnative}, and anything else (the
   * two physical libraries included) itself.
   */
  static Mapping collapsedMapping(Object value) {
    Set<String> merged = new HashSet<>();
    for (Method m : value.getClass().getDeclaredMethods()) {
      String n = m.getName();
      if (!Modifier.isNative(m.getModifiers()) || m.getParameterCount() != 0) continue;
      if (n.startsWith("lib") && n.endsWith("_so") && n.length() > 6) {
        merged.add(n.substring(3, n.length() - 3));
      }
    }
    Function<String, String> map =
        name -> {
          if (!merged.contains(name) || name.equals("reactnative")) return name;
          if (name.equals("hermestooling")) return name;
          return HERMES_TOOLING.contains(name) ? "hermestooling" : "reactnative";
        };
    Method onLoad = collapsedOnLoad(value.getClass());
    onLoad.setAccessible(true);
    return new Mapping(value, map, onLoad);
  }

  /**
   * The {@code invokeJniOnload} of a collapsed mapping ({@link #collapsedMapping}), or null when
   * {@code type} is not one: a class with jni_lib_merge's natives for {@code reactnative} and one
   * public {@code String -> void} instance method.
   */
  static Method collapsedOnLoad(Class<?> type) {
    if (type.isInterface() || type.isPrimitive() || type.isArray()) return null;
    boolean reactNative = false;
    Method onLoad = null;
    for (Method m : type.getDeclaredMethods()) {
      int mods = m.getModifiers();
      if (Modifier.isNative(mods)) {
        if (m.getName().equals("libreactnative_so") && m.getParameterCount() == 0) {
          reactNative = true;
        }
        continue;
      }
      if (m.isSynthetic() || Modifier.isStatic(mods) || !Modifier.isPublic(mods)) continue;
      if (m.getReturnType() != void.class || m.getParameterCount() != 1) continue;
      if (m.getParameterTypes()[0] != String.class) continue;
      if (onLoad != null) return null;
      onLoad = m;
    }
    return reactNative ? onLoad : null;
  }

  /** An {@code ExternalSoMapping}, by shape: an interface of exactly its two methods. */
  static boolean isMapping(Class<?> type) {
    if (!type.isInterface()) return false;
    Method[] methods = type.getDeclaredMethods();
    if (methods.length != 2) return false;
    boolean mapsName = false, initializes = false;
    for (Method m : methods) {
      if (m.getParameterCount() != 1 || m.getParameterTypes()[0] != String.class) return false;
      if (m.getReturnType() == String.class) mapsName = true;
      if (m.getReturnType() == void.class) initializes = true;
    }
    return mapsName && initializes;
  }

  /** The mapping interface's {@code String -> returns} method, or null. */
  private static Method mappingMethod(Object mapping, Class<?> returns) {
    for (Class<?> type : mapping.getClass().getInterfaces()) {
      if (!isMapping(type)) continue;
      for (Method m : type.getDeclaredMethods()) {
        if (m.getReturnType() == returns) {
          m.setAccessible(true);
          return m;
        }
      }
    }
    return null;
  }

  private static Object call(Method method, Object target, String name) {
    try {
      return method.invoke(target, name);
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
