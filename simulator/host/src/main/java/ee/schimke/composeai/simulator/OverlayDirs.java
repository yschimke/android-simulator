package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.net.URISyntaxException;
import java.net.URL;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * The directories of class files on the app's class path: a live reload's changed classes, ahead of
 * the APK's. Read from disk at each request, since the CLI fills a standby's only when it takes
 * over ({@link Standby}).
 */
final class OverlayDirs {

  static final OverlayDirs NONE = new OverlayDirs(List.of());

  private final List<File> dirs;

  private OverlayDirs(List<File> dirs) {
    this.dirs = dirs;
  }

  /** The directories among [urls], in order. */
  static OverlayDirs of(URL[] urls) {
    List<File> dirs = new ArrayList<>();
    for (URL url : urls) {
      if (url == null || !"file".equals(url.getProtocol())) continue;
      try {
        File file = new File(url.toURI());
        if (file.isDirectory()) dirs.add(file);
      } catch (URISyntaxException | IllegalArgumentException e) {
        // Not a file path: no directory of ours.
      }
    }
    return dirs.isEmpty() ? NONE : new OverlayDirs(dirs);
  }

  /** The first directory's copy of class resource [name], or null when none has it. */
  byte[] read(String name) {
    if (!name.endsWith(".class")) return null;
    for (File dir : dirs) {
      File file = new File(dir, name);
      if (!file.isFile()) continue;
      try {
        return Files.readAllBytes(file.toPath());
      } catch (IOException e) {
        throw new IllegalStateException("cannot read the reloaded class " + file, e);
      }
    }
    return null;
  }
}
