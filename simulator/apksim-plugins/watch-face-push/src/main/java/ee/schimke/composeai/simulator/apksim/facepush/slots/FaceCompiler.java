package ee.schimke.composeai.simulator.apksim.facepush.slots;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;

/**
 * Makes a pushed face ready for the simulator's own player, the {@code wff-runtime} plugin, which
 * takes a face compiled and finds it in the folders of {@value #FOLDERS}. Without that plugin, or
 * the compiler, there is nothing to do: another runtime reads the APK itself.
 */
final class FaceCompiler {
  private static final String PREFIX = "composeai.simulator.";
  static final String FOLDERS = PREFIX + "dwfDir";
  private static final String MANIFEST = "compiled-manifest.json";
  private static final String MAIN = "ee.schimke.composeai.cli.simulator.ApkDwfCompilerMain";
  private static final long SECONDS = 120;

  /** The folder that has the face of {@code apk} compiled, which the player now knows, or null. */
  Path compile(Path apk) {
    try {
      Path folder = unpack(apk);
      if (folder == null) folder = run(apk);
      if (folder != null) folders(folder.toString(), true);
      return folder;
    } catch (IOException e) {
      System.err.println("[facepush] cannot compile the face: " + e);
      return null;
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return null;
    }
  }

  /** The player no longer has the face. The compiler's folders are a cache, and stay. */
  void forget(Path folder) {
    if (folder != null) folders(folder.toString(), false);
  }

  private static synchronized void folders(String folder, boolean add) {
    List<String> all = new ArrayList<>();
    for (String known : System.getProperty(FOLDERS, "").split(File.pathSeparator)) {
      if (!known.isEmpty() && !known.equals(folder)) all.add(known);
    }
    // First: the player takes the first face of a package.
    if (add) all.add(0, folder);
    System.setProperty(FOLDERS, String.join(File.pathSeparator, all));
  }

  /** A face that was compiled as it was built has the result in its APK. */
  private static Path unpack(Path apk) throws IOException {
    try (ZipFile zip = new ZipFile(apk.toFile())) {
      if (zip.getEntry(MANIFEST) == null) return null;
      Path folder = Files.createTempDirectory(apk.getParent(), "compiled-").toRealPath();
      for (ZipEntry entry : Collections.list(zip.entries())) {
        Path to = folder.resolve(entry.getName()).normalize();
        if (entry.isDirectory() || !to.startsWith(folder)) continue;
        Files.createDirectories(to.getParent());
        try (InputStream in = zip.getInputStream(entry)) {
          Files.copy(in, to);
        }
      }
      return folder;
    }
  }

  /** The simulator's compiler, in a process of its own, as `AgloseBridge` names it. */
  private static Path run(Path apk) throws IOException, InterruptedException {
    String classpath = System.getProperty(PREFIX + "dwfExtractorClasspath", "");
    if (classpath.isEmpty()) return null;
    String java =
        System.getProperty(PREFIX + "dwfJava", System.getProperty("java.home") + "/bin/java");
    List<String> command = new ArrayList<>(List.of(java, "-Xmx512m", "-Djava.awt.headless=true"));
    for (String own : List.of("libRcjvmDir", "skikoDir")) {
      String value = System.getProperty("composeai.cli." + own);
      if (value != null) command.add("-Dcomposeai.cli." + own + "=" + value);
    }
    command.addAll(List.of("-cp", classpath, MAIN, "--apk", apk.toString(), "--java", java));
    command.addAll(
        List.of("--robolectric-cp", System.getProperty(PREFIX + "dwfRobolectricClasspath", "")));
    String cache = System.getProperty(PREFIX + "dwfCacheRoot");
    if (cache != null) command.addAll(List.of("--cache-root", cache));
    Path said = Files.createTempFile(apk.getParent(), "compiler-", ".txt");
    try {
      Process process =
          new ProcessBuilder(command)
              .redirectOutput(said.toFile())
              .redirectError(ProcessBuilder.Redirect.INHERIT)
              .start();
      if (!process.waitFor(SECONDS, TimeUnit.SECONDS)) {
        process.destroyForcibly();
        System.err.println("[facepush] the compiler took longer than " + SECONDS + " s");
        return null;
      }
      String[] lines = Files.readString(said, StandardCharsets.UTF_8).trim().split("\\R");
      Path folder = Path.of(lines[lines.length - 1].trim());
      if (process.exitValue() == 0 && Files.isRegularFile(folder.resolve(MANIFEST))) return folder;
      System.err.println(
          "[facepush] the compiler ended with " + process.exitValue() + ": " + Arrays.asList(lines));
      return null;
    } finally {
      Files.deleteIfExists(said);
    }
  }
}
