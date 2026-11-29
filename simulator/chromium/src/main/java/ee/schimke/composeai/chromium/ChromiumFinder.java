package ee.schimke.composeai.chromium;

import java.io.File;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Map;

/**
 * Where the simulator's browsers find a Chromium, in this order:
 *
 * <ol>
 *   <li>{@code -Dcomposeai.simulator.chromium}, then {@code $COMPOSE_PREVIEW_CHROMIUM};
 *   <li>{@code $CHROME_PATH};
 *   <li>the Chromium family on {@code PATH}: {@code chromium}, {@code chromium-browser}, {@code
 *       google-chrome}, {@code google-chrome-stable}, {@code chrome}, {@code microsoft-edge},
 *       {@code microsoft-edge-stable}, each name in every directory before the next name;
 *   <li>macOS's {@code /Applications} (and {@code ~/Applications}): Chromium, Google Chrome,
 *       Microsoft Edge;
 *   <li>Playwright's caches, {@code $PLAYWRIGHT_BROWSERS_PATH}, {@code ~/.cache/ms-playwright},
 *       {@code ~/Library/Caches/ms-playwright} and {@code /opt/pw-browsers}: the newest {@code
 *       chromium-<n>} build of each;
 *   <li>{@code chrome-headless-shell}, on {@code PATH} or in those caches, only when there is
 *       nothing else: it has no window, and runs headless whatever is asked.
 * </ol>
 *
 * A headless launch ({@link #find(Lookup, boolean)}) takes {@code chrome-headless-shell} straight
 * after the property and {@code $COMPOSE_PREVIEW_CHROMIUM}, ahead of {@code $CHROME_PATH}, which
 * other tools share: it needs about 40% less memory than a full Chromium (232 MB against 373 MB for
 * the same sign-in), which counts in an agent's cloud session.
 *
 * An explicit choice (the property, {@code $COMPOSE_PREVIEW_CHROMIUM}, {@code $CHROME_PATH}) is
 * taken as given, so that a wrong one fails to start rather than silently running another.
 */
public final class ChromiumFinder {

  /** {@code -Dcomposeai.simulator.chromium}: the Chromium binary, ahead of everything else. */
  public static final String BINARY_PROPERTY = "composeai.simulator.chromium";

  /** {@code $COMPOSE_PREVIEW_CHROMIUM}: the Chromium binary. */
  public static final String BINARY_ENV = "COMPOSE_PREVIEW_CHROMIUM";

  /** {@code $CHROME_PATH}, which Puppeteer and Lighthouse also read. */
  public static final String CHROME_PATH_ENV = "CHROME_PATH";

  /** {@code $PLAYWRIGHT_BROWSERS_PATH}: where Playwright keeps its browsers, when not its cache. */
  public static final String PLAYWRIGHT_ENV = "PLAYWRIGHT_BROWSERS_PATH";

  static final List<String> PATH_NAMES =
      List.of(
          "chromium",
          "chromium-browser",
          "google-chrome",
          "google-chrome-stable",
          "chrome",
          "microsoft-edge",
          "microsoft-edge-stable");

  static final List<String> MAC_APPS =
      List.of(
          "Chromium.app/Contents/MacOS/Chromium",
          "Google Chrome.app/Contents/MacOS/Google Chrome",
          "Microsoft Edge.app/Contents/MacOS/Microsoft Edge");

  /** A Playwright {@code chromium-<n>/} build's binary, per platform. */
  static final List<String> PLAYWRIGHT_CHROMIUM =
      List.of(
          "chrome-linux64/chrome",
          "chrome-linux/chrome",
          "chrome-mac-arm64/Chromium.app/Contents/MacOS/Chromium",
          "chrome-mac/Chromium.app/Contents/MacOS/Chromium",
          "chrome-win64/chrome.exe",
          "chrome-win/chrome.exe");

  static final List<String> HEADLESS_SHELL_NAMES = List.of("chrome-headless-shell", "headless_shell");

  /** A Playwright {@code chromium_headless_shell-<n>/} build's binary, per platform. */
  static final List<String> PLAYWRIGHT_HEADLESS_SHELL =
      List.of(
          "chrome-headless-shell-linux64/chrome-headless-shell",
          "chrome-linux/headless_shell",
          "chrome-headless-shell-mac-arm64/chrome-headless-shell",
          "chrome-headless-shell-mac-x64/chrome-headless-shell",
          "chrome-mac/headless_shell",
          "chrome-headless-shell-win64/chrome-headless-shell.exe");

  /** What a search reads, so a test can give its own. */
  public static final class Lookup {
    final String property;
    final Map<String, String> env;
    final File home;
    final List<File> applications;
    final List<File> playwrightRoots;

    /**
     * [property] the system property's value, [env] the environment, [home] the user's home,
     * [applications] macOS's application folders, [systemPlaywright] the system-wide Playwright
     * install ({@code /opt/pw-browsers}).
     */
    public Lookup(
        String property,
        Map<String, String> env,
        File home,
        List<File> applications,
        File systemPlaywright) {
      this.property = property;
      this.env = env;
      this.home = home;
      this.applications = applications;
      List<File> roots = new ArrayList<>();
      String given = env.get(PLAYWRIGHT_ENV);
      if (given != null && !given.isBlank() && !given.equals("0")) roots.add(new File(given));
      roots.add(new File(home, ".cache/ms-playwright"));
      roots.add(new File(home, "Library/Caches/ms-playwright"));
      if (systemPlaywright != null) roots.add(systemPlaywright);
      this.playwrightRoots = roots;
    }

    /** This process's. */
    public static Lookup current() {
      File home = new File(System.getProperty("user.home", ""));
      return new Lookup(
          System.getProperty(BINARY_PROPERTY),
          System.getenv(),
          home,
          List.of(new File("/Applications"), new File(home, "Applications")),
          new File("/opt/pw-browsers"));
    }
  }

  /** The Chromium to run, or null when there is none ({@link ChromiumFinder}'s order). */
  public static File find() {
    return find(Lookup.current());
  }

  /** The Chromium to run [headless]ly or not, or null when there is none. */
  public static File find(boolean headless) {
    return find(Lookup.current(), headless);
  }

  /** As {@link #find()}, reading [lookup]. */
  public static File find(Lookup lookup) {
    return find(lookup, false);
  }

  /**
   * As {@link #find()}, reading [lookup]; when [headless], a {@code chrome-headless-shell} before
   * {@code $CHROME_PATH} and a full Chromium.
   */
  public static File find(Lookup lookup, boolean headless) {
    if (lookup.property != null && !lookup.property.isBlank()) return new File(lookup.property);
    String given = lookup.env.get(BINARY_ENV);
    if (given != null && !given.isBlank()) return new File(given);
    List<File> path = pathDirs(lookup.env);
    // Before $CHROME_PATH, which other tools share (a sandbox sets it for Puppeteer): ours is the
    // explicit choice of a browser for the simulator.
    File found = headless ? headlessShell(lookup, path) : null;
    if (found != null) return found;
    String chromePath = lookup.env.get(CHROME_PATH_ENV);
    if (chromePath != null && !chromePath.isBlank()) return new File(chromePath);
    found = onPath(path, PATH_NAMES);
    if (found != null) return found;
    for (File applications : lookup.applications) {
      found = firstExecutable(applications, MAC_APPS);
      if (found != null) return found;
    }
    for (File root : lookup.playwrightRoots) {
      found = playwright(root, "chromium-", PLAYWRIGHT_CHROMIUM);
      if (found != null) return found;
    }
    return headlessShell(lookup, path);
  }

  private static File headlessShell(Lookup lookup, List<File> path) {
    File found = onPath(path, HEADLESS_SHELL_NAMES);
    if (found != null) return found;
    for (File root : lookup.playwrightRoots) {
      found = playwright(root, "chromium_headless_shell-", PLAYWRIGHT_HEADLESS_SHELL);
      if (found != null) return found;
    }
    return null;
  }

  /** Whether [binary] is a {@code chrome-headless-shell}, which has no window. */
  public static boolean isHeadlessShell(File binary) {
    String name = binary.getName();
    return name.startsWith("chrome-headless-shell") || name.startsWith("headless_shell");
  }

  private static List<File> pathDirs(Map<String, String> env) {
    List<File> dirs = new ArrayList<>();
    String path = env.get("PATH");
    if (path == null) return dirs;
    for (String dir : path.split(File.pathSeparator)) if (!dir.isBlank()) dirs.add(new File(dir));
    return dirs;
  }

  private static File onPath(List<File> path, List<String> names) {
    for (String name : names) {
      for (File dir : path) {
        File file = new File(dir, name);
        if (executable(file)) return file;
      }
    }
    return null;
  }

  private static File firstExecutable(File dir, List<String> relative) {
    for (String each : relative) {
      File file = new File(dir, each);
      if (executable(file)) return file;
    }
    return null;
  }

  /** The newest {@code <prefix><n>/} build under [root] with one of [binaries]. */
  private static File playwright(File root, String prefix, List<String> binaries) {
    File[] builds =
        root.listFiles(
            f -> f.isDirectory() && f.getName().startsWith(prefix) && revision(f, prefix) >= 0);
    if (builds == null) return null;
    List<File> newestFirst = new ArrayList<>(List.of(builds));
    newestFirst.sort(Comparator.comparingLong((File f) -> revision(f, prefix)).reversed());
    for (File build : newestFirst) {
      File found = firstExecutable(build, binaries);
      if (found != null) return found;
    }
    return null;
  }

  private static long revision(File build, String prefix) {
    try {
      return Long.parseLong(build.getName().substring(prefix.length()));
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static boolean executable(File file) {
    return file.isFile() && file.canExecute();
  }

  private ChromiumFinder() {}
}
