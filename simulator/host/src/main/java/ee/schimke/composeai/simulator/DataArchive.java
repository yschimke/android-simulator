package ee.schimke.composeai.simulator;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Comparator;
import java.util.stream.Stream;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/**
 * A {@code snapshotData} snapshot as one zip, for the {@code exportData} command: what a session
 * hands to another machine (the web viewer's "Continue on desktop") to resume the app with its
 * data. Entries are the snapshot's paths, {@code /}-separated; directories are implied.
 */
final class DataArchive {
  private DataArchive() {}

  /** The files under {@code dir}, zipped. */
  static byte[] zip(File dir) throws IOException {
    Path root = dir.toPath();
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes);
        Stream<Path> walk = Files.walk(root)) {
      for (Path file : (Iterable<Path>) walk.sorted()::iterator) {
        if (!Files.isRegularFile(file)) continue;
        zip.putNextEntry(new ZipEntry(root.relativize(file).toString().replace(File.separatorChar, '/')));
        Files.copy(file, zip);
        zip.closeEntry();
      }
    }
    return bytes.toByteArray();
  }

  static void deleteTree(File dir) {
    if (!dir.exists()) return;
    try (Stream<Path> walk = Files.walk(dir.toPath())) {
      walk.sorted(Comparator.reverseOrder()).forEach(p -> p.toFile().delete());
    } catch (IOException e) {
      System.err.println("compose-preview: could not delete " + dir + ": " + e);
    }
  }
}
