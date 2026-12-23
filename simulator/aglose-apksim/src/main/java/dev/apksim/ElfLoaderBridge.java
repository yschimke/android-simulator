package dev.apksim;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.UnaryOperator;

/**
 * The simulator's way into {@link ElfLoader}, a copy of apksim's that is package-private and takes
 * its settings from {@code apksim.*} properties. Loaded by the sandbox's class loader, as the app's
 * classes are: ElfLoader binds a library's natives to classes of its own loader.
 */
public final class ElfLoaderBridge {
  private static Path directory;
  private static volatile UnaryOperator<String> refusal = path -> null;

  private ElfLoaderBridge() {}

  /**
   * Starts the loader over [dir], which the launcher prepared: {@code lib/} holds the APK's
   * libraries for this machine's ABI, with ElfLoader's own marker that they are all there, and
   * {@code runtime/} libelfloader. Once a process; a later call with the same directory does
   * nothing.
   */
  public static synchronized void open(Path dir) {
    if (dir.equals(directory)) return;
    if (directory != null) throw new IllegalStateException("the ELF loader has " + directory);
    if (!Files.exists(dir.resolve("lib/.extracted"))) {
      throw new UnsatisfiedLinkError(dir + " is not a directory of extracted libraries");
    }
    System.setProperty("apksim.cache", dir.toString());
    System.setProperty("apksim.runtime", dir.resolve("runtime").toString());
    System.load(HostOs.runtimeLib("libelfloader").toString());
    nativeReady(dir.resolve("lib").toString());
    unserved(List.of()); // which is how the native side learns of this class, for refusal
    directory = dir;
  }

  /**
   * Has [library], one of the simulator's own that stands in for a platform library (Android's
   * EGL, windows, audio) and is loaded already, serve the app's. False if it is not loaded.
   */
  public static boolean platform(Path library) {
    return nativePlatform(library.toString());
  }

  /** Loads {@code lib/[fileName]} for the app: its JNI_OnLoad runs and its Java_* are bound. */
  public static void load(String fileName) {
    ElfLoader.load(fileName);
  }

  /** As {@link #load}, a library file from elsewhere: one the app unpacked itself. */
  public static void loadFile(String path) {
    ElfLoader.loadFile(path, null);
  }

  /**
   * Whether the load that just threw on this thread failed because its JNI_OnLoad said so. Another
   * load of that library would pass it over, JNI_OnLoad having run. Answers once.
   */
  public static boolean onLoadFailed() {
    return nativeOnloadFailed();
  }

  /** Those of [imports], symbol names, that no part of the loader's Android C library serves. */
  public static List<String> unserved(List<String> imports) {
    List<String> missing = new ArrayList<>();
    for (String name : nativeUnserved(imports.toArray(new String[0]))) {
      if (name == null) break;
      missing.add(name);
    }
    return missing;
  }

  /** What says why a library that native code opens is not to be loaded, or null to load it. */
  public static void check(UnaryOperator<String> check) {
    refusal = check;
  }

  /** Called by native code's {@code dlopen}, with a library's path (host-natives/elfloader). */
  private static String refusal(String path) {
    return refusal.apply(path);
  }

  /** The unserved names first, then nulls (host-natives/elfloader/simulator.c). */
  private static native String[] nativeUnserved(String[] names);

  /** Has native code's {@code dlopen} find the libraries in [dir] (host-natives/elfloader/onload.c). */
  private static native void nativeReady(String dir);

  private static native boolean nativePlatform(String path);

  private static native boolean nativeOnloadFailed();
}
