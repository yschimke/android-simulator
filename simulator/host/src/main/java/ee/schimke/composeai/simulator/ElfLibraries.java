package ee.schimke.composeai.simulator;

import dev.apksim.ElfLoaderBridge;
import dev.apksim.HostOs;
import ee.schimke.composeai.simulator.errors.ErrorReport;
import java.io.File;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Deque;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Where the app's {@code System.loadLibrary} and {@code System.load} go in a launch with the ELF
 * loader ({@link LoadLibraryHook} redirects them): to a host build on {@code java.library.path} if
 * there is one, else to the APK's own library, mapped and linked in this process by apksim's loader
 * ({@link ElfLoaderBridge}, docs/design/SIMULATOR_NATIVE_LIBRARIES.md), else to the JVM, whose error the
 * app then gets.
 *
 * <p>A library that needs something the loader has no implementation of is refused before any of
 * it runs, with an {@link UnsatisfiedLinkError} and an entry in the {@link ErrorReport} naming what
 * it needs. Left to itself the loader binds such an import to a stub that logs and answers 0.
 */
public final class ElfLibraries {

  /**
   * The directory the launcher readied (its {@code ElfLoader}): the APK's libraries in {@code lib/}
   * and the loader in {@code runtime/}. Unset in a launch without the loader.
   */
  public static final String PROPERTY = "composeai.simulator.elf.dir";

  private static final String AREA = "native library";

  /**
   * AHardwareBuffer's functions, which the loader has only failing stubs of, as a device's fail
   * without the memory for one. No reason to refuse a library: neither allocate nor
   * fromHardwareBuffer gives a buffer to call the others with. React Native's Nitro modules all
   * need libNitroModules, which imports them for the rare module that passes such a buffer.
   */
  private static final String HARDWARE_BUFFER = "AHardwareBuffer_";

  /** Names an error lists before "and N more". */
  private static final int LISTED = 12;

  /** The libraries loaded for the app, by file name. */
  private static final Set<String> LOADED = ConcurrentHashMap.newKeySet();

  /** Why each library whose JNI_OnLoad failed did, by path: ART does not run it a second time. */
  private static final Map<String, String> FAILED = new ConcurrentHashMap<>();

  /** What the libraries loaded so far define, and so serve to a later one. */
  private static final Set<String> EXPORTS = ConcurrentHashMap.newKeySet();

  private ElfLibraries() {}

  /** Whether this launch has the ELF loader. */
  static boolean active() {
    return !System.getProperty(PROPERTY, "").isEmpty();
  }

  /** The APK's libraries as the launcher extracted them, or null without the loader. */
  static File libraryDir() {
    return active() ? new File(System.getProperty(PROPERTY), "lib") : null;
  }

  /** {@code System.loadLibrary}. */
  public static void loadLibrary(String name) {
    if (hostBuild(name) == null && active()) {
      File library = new File(libraryDir(), mapLibraryName(name));
      if (name.indexOf('/') < 0 && library.isFile()) {
        loadElf(library, true);
        return;
      }
    }
    // Flutter's host engine opens the APK's libraries by itself, for Dart (host-natives/flutter).
    if (active() && name.equals("flutter")) open();
    System.loadLibrary(name);
  }

  /** {@code Runtime.loadLibrary}. */
  public static void loadLibrary(Runtime runtime, String name) {
    runtime.getClass(); // a null receiver throws, as the call it replaces would
    loadLibrary(name);
  }

  /**
   * {@code System.load}. A path into {@code nativeLibraryDir}, or to a file that is not there (one
   * built from a device's folders), means the APK's library of that name; any other Android library
   * (one the app unpacked itself) is loaded from where it is.
   */
  public static void load(String path) {
    File file = new File(path);
    String fileName = file.getName();
    if (active() && fileName.startsWith("lib") && fileName.endsWith(".so")) {
      String name = fileName.substring(3, fileName.length() - 3);
      File own = new File(libraryDir(), fileName);
      if (own.isFile() && (!file.exists() || same(file, own))) {
        loadLibrary(name);
        return;
      }
      if (file.isFile() && android(file)) {
        String host = hostBuild(name);
        if (host != null) System.load(host);
        else loadElf(file, false);
        return;
      }
    }
    System.load(path);
  }

  /** {@code Runtime.load}. */
  public static void load(Runtime runtime, String path) {
    runtime.getClass();
    load(path);
  }

  /** {@code System.mapLibraryName}, as Android has it whatever the host calls its libraries. */
  public static String mapLibraryName(String name) {
    return "lib" + name.toString() + ".so";
  }

  /** The host build of [name] on {@code java.library.path}, or null. */
  private static String hostBuild(String name) {
    String fileName = System.mapLibraryName(name);
    for (String dir : System.getProperty("java.library.path", "").split(File.pathSeparator)) {
      if (dir.isEmpty()) continue;
      File library = new File(dir, fileName);
      if (library.isFile()) return library.getAbsolutePath();
    }
    return null;
  }

  private static boolean same(File a, File b) {
    try {
      return a.getCanonicalFile().equals(b.getCanonicalFile());
    } catch (IOException e) {
      return false;
    }
  }

  /** Whether [file] is an ELF library that is not this (glibc) host's own. */
  private static boolean android(File file) {
    try {
      ElfFile elf = ElfFile.read(file);
      return elf != null && !elf.needed.contains("libc.so.6");
    } catch (IOException e) {
      return false;
    }
  }

  /**
   * Takes no lock of its own: a library's JNI_OnLoad may wait for a thread that opens another. The
   * loader loads one at a time.
   */
  private static void loadElf(File library, boolean fromApk) {
    if (fromApk && LOADED.contains(library.getName())) return;
    String failure = FAILED.get(library.getPath());
    if (failure != null) throw new UnsatisfiedLinkError(failure);
    try {
      open();
      Map<String, ElfFile> libraries = withDependencies(library);
      check(library, libraries);
      try {
        if (fromApk) ElfLoaderBridge.load(library.getName());
        else ElfLoaderBridge.loadFile(library.getPath());
      } catch (Throwable e) {
        // Whatever it threw: an exception JNI_OnLoad left pending is the app's to see.
        if (ElfLoaderBridge.onLoadFailed()) {
          FAILED.put(library.getPath(), REFUSED + library.getName() + ": JNI_OnLoad failed: " + e);
        }
        throw e;
      }
      for (ElfFile elf : libraries.values()) EXPORTS.addAll(elf.exports);
      if (fromApk) LOADED.add(library.getName());
    } catch (IOException e) {
      throw refused(library.getName() + ": " + e.getMessage());
    } catch (UnsatisfiedLinkError e) {
      String message = String.valueOf(e.getMessage());
      if (message.startsWith(REFUSED)) throw e;
      if (message.contains("--move-shared-data")) {
        message += " (here: --jvm-opt -Dapksim.moveSharedData=true)";
      }
      if (message.contains("returned from JNI_OnLoad")) {
        message = library.getName() + ": " + message;
      }
      throw refused(message);
    }
  }

  private static boolean opened;

  /** Starts the loader, with what stands in for the platform's libraries if the launcher has it. */
  private static synchronized void open() {
    ElfLoaderBridge.open(Path.of(System.getProperty(PROPERTY)));
    if (opened) return;
    opened = true;
    ElfLoaderBridge.check(ElfLibraries::refusal);
    String platform = System.getProperty(SoLoaderHost.BIONIC_DIR, "");
    if (platform.isEmpty()) return;
    SoLoaderHost.preloadBionic();
    File[] standIns = new File(platform).listFiles((dir, name) -> name.endsWith(".so"));
    if (standIns == null) return;
    Arrays.sort(standIns);
    // One the host could not load (libGLESv2.so without the host's OpenGL ES) is not there.
    for (File standIn : standIns) ElfLoaderBridge.platform(standIn.toPath());
  }

  /** Why native code's {@code dlopen} is not to load the library at [path], or null to load it. */
  private static String refusal(String path) {
    try {
      File library = new File(path);
      Map<String, ElfFile> libraries = withDependencies(library);
      check(library, libraries);
      for (ElfFile elf : libraries.values()) EXPORTS.addAll(elf.exports);
      return null;
    } catch (IOException e) {
      return null; // for the loader to say
    } catch (UnsatisfiedLinkError e) {
      return e.getMessage();
    }
  }

  private static final String REFUSED = "the ELF loader refused ";

  /** On Linux, glibc's linker takes some of what the loader does not. */
  private static final String OTHERWISE =
      " (ANDROID_SIMULATOR_ELF_LOADER=off runs the app's libraries without the loader)";

  private static UnsatisfiedLinkError refused(String why) {
    String message = REFUSED + why + (HostOs.MAC ? "" : OTHERWISE);
    ErrorReport.simulator(AREA, message);
    return new UnsatisfiedLinkError(message);
  }

  /** [library] and those of the APK's that it needs, however indirectly, by file name. */
  private static Map<String, ElfFile> withDependencies(File library) throws IOException {
    Map<String, ElfFile> found = new LinkedHashMap<>();
    Deque<File> left = new ArrayDeque<>(List.of(library));
    while (!left.isEmpty()) {
      File file = left.remove();
      if (found.containsKey(file.getName())) continue;
      ElfFile elf = ElfFile.read(file);
      if (elf == null) throw new IOException(file.getName() + " is not a 64-bit ELF library");
      found.put(file.getName(), elf);
      for (String needed : elf.needed) {
        File dependency = new File(libraryDir(), needed);
        if (dependency.isFile()) left.add(dependency);
      }
    }
    return found;
  }

  /**
   * Throws for imports of [libraries] that the loader would leave as stubs: those that neither the
   * loader nor a library loaded by then has. The loader binds a library's imports as it loads it,
   * after the libraries it needs, so one that calls back into the library that needs it finds
   * nothing there, though Android's linker would.
   */
  private static void check(File library, Map<String, ElfFile> libraries) {
    Map<String, ElfFile> ordered = new LinkedHashMap<>();
    order(library.getName(), libraries, ordered, new LinkedHashSet<>());
    Set<String> served = new HashSet<>(EXPORTS);
    List<String> problems = new ArrayList<>();
    for (Map.Entry<String, ElfFile> entry : ordered.entrySet()) {
      served.addAll(entry.getValue().exports);
      Set<String> imports = new LinkedHashSet<>(entry.getValue().imports);
      imports.removeAll(served);
      imports.removeIf(name -> name.startsWith(HARDWARE_BUFFER));
      List<String> missing = ElfLoaderBridge.unserved(List.copyOf(imports));
      if (missing.isEmpty()) continue;
      String who =
          entry.getKey().equals(library.getName())
              ? "it"
              : entry.getKey() + ", which it needs,";
      List<String> later = new ArrayList<>();
      List<String> nowhere = new ArrayList<>();
      for (String name : missing) {
        boolean has = libraries.values().stream().anyMatch(elf -> elf.exports.contains(name));
        (has ? later : nowhere).add(name);
      }
      if (!nowhere.isEmpty()) {
        problems.add(
            who + uses(nowhere) + " of Android's that the loader has no implementation of: "
                + listed(nowhere));
      }
      if (!later.isEmpty()) {
        problems.add(
            who + uses(later) + " of a library that the loader only loads after it: "
                + listed(later));
      }
    }
    if (!problems.isEmpty()) {
      throw refused(library.getName() + ": " + String.join("; ", problems));
    }
  }

  private static String uses(List<String> names) {
    return " uses " + names.size() + (names.size() == 1 ? " function" : " functions");
  }

  private static String listed(List<String> names) {
    String listed = String.join(", ", names.subList(0, Math.min(LISTED, names.size())));
    return names.size() > LISTED ? listed + " and " + (names.size() - LISTED) + " more" : listed;
  }

  /**
   * Puts [name] and what it needs in [ordered] as the loader loads them, each after its own needs.
   * Throws for libraries that need each other, over which the loader would recurse until it crashed.
   */
  private static void order(
      String name, Map<String, ElfFile> libraries, Map<String, ElfFile> ordered, Set<String> asking) {
    ElfFile elf = libraries.get(name);
    if (elf == null || ordered.containsKey(name)) return;
    if (!asking.add(name)) {
      throw refused(name + ": it needs itself, through " + String.join(", ", asking));
    }
    for (String needed : elf.needed) order(needed, libraries, ordered, asking);
    asking.remove(name);
    ordered.put(name, elf);
  }
}
