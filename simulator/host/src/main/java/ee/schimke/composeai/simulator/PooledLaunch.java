package ee.schimke.composeai.simulator;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

/**
 * The launcher's half of a pooled simulator ({@code PooledBind} is the sandbox's): a JVM started
 * before its app is known, which pays ahead what every launch of its SDK pays the same way.
 *
 * <p>Started with {@link PooledBind#PROPERTY} and no APK, {@code LaunchMain} builds the sandbox
 * with nothing on the app's class path, then loads (without initialising) the classes of the
 * {@linkplain #index index}: the framework's, Robolectric's and the simulator's, which a launch of
 * any app loads from the same jars. That is most of the class loading before an app's first frame,
 * and a pooled JVM does it before anyone is waiting. Then it waits for its app.
 *
 * <p>The index is what a boot loaded that did not come from the APK; {@link #RECORD_PROPERTY}
 * writes one when a launch is ready ({@code scripts/preload_index.py} regenerates the shipped one).
 * A class an index names that this SDK lacks is skipped: one index serves every SDK.
 */
final class PooledLaunch {

  /** A file of class names to preload instead of the shipped index, or {@code none}. */
  static final String INDEX_PROPERTY = "composeai.simulator.preloadIndex";

  /** Where to write, once the launch is ready, the classes it loaded that any app's would. */
  static final String RECORD_PROPERTY = "composeai.simulator.recordPreloadIndex";

  /** The shipped index, beside this class. */
  static final String INDEX_RESOURCE = "preload-classes.txt";

  private PooledLaunch() {}

  static boolean enabled() {
    return Boolean.getBoolean(PooledBind.PROPERTY);
  }

  /** The class names to preload: [INDEX_PROPERTY]'s file, else the shipped index. */
  static List<String> index() {
    String configured = System.getProperty(INDEX_PROPERTY);
    if ("none".equals(configured)) return List.of();
    try {
      if (configured != null && !configured.isBlank()) {
        return names(Files.newInputStream(Path.of(configured)));
      }
      InputStream shipped = PooledLaunch.class.getResourceAsStream(INDEX_RESOURCE);
      return shipped == null ? List.of() : names(shipped);
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  static List<String> names(InputStream in) throws IOException {
    List<String> names = new ArrayList<>();
    try (BufferedReader reader =
        new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8))) {
      String line;
      while ((line = reader.readLine()) != null) {
        line = line.trim();
        if (!line.isEmpty() && !line.startsWith("#")) names.add(line);
      }
    }
    return names;
  }

  /**
   * Loads [names] into [loader] without initialising them; returns how many it found. Static
   * initialisers run when the app first uses a class, as in any launch.
   */
  static int preload(ClassLoader loader, List<String> names) {
    int loaded = 0;
    for (String name : names) {
      try {
        Class.forName(name, false, loader);
        loaded++;
      } catch (ClassNotFoundException | LinkageError e) {
        // Not in this SDK, or not loadable without the app: it loads when a launch asks.
      }
    }
    return loaded;
  }

  /**
   * With [RECORD_PROPERTY] set, writes [loader]'s app-independent classes to that file once the
   * launch is ready and its first frames have drawn, on a daemon thread that waits for it.
   */
  private static final long SETTLE_MS = 2_000;

  static void recordWhenReady(SimulatorSandboxClassLoader loader) {
    String file = System.getProperty(RECORD_PROPERTY);
    if (file == null || file.isBlank()) return;
    Thread recorder =
        new Thread(
            () -> {
              String ready = Startup.PREFIX + Startup.READY;
              while (System.getProperty(ready) == null) {
                try {
                  Thread.sleep(100);
                } catch (InterruptedException e) {
                  return;
                }
              }
              try {
                // Ready is the first activity resumed; its first frames (text layout) follow.
                Thread.sleep(SETTLE_MS);
              } catch (InterruptedException e) {
                return;
              }
              List<String> names = loader.appIndependentClasses();
              try {
                Files.write(Path.of(file), names, StandardCharsets.UTF_8);
                System.err.println(
                    "android-simulator: wrote " + names.size() + " preload classes to " + file);
              } catch (IOException e) {
                System.err.println("android-simulator: cannot write the preload index: " + e);
              }
            },
            "preload-index");
    recorder.setDaemon(true);
    recorder.start();
  }
}
