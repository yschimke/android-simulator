package ee.schimke.composeai.simulator;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * A headless Chromium on the host, launched by the simulator and driven over the DevTools protocol:
 * the engine of the device's browser ({@code --browser device}). One process for the simulator JVM,
 * started on first use, with a profile of its own that lasts as long as it does; each page the
 * device shows is a target of it ({@link ChromiumTab}).
 *
 * <p>The binary is {@code -Dcomposeai.simulator.chromium}, else {@code $COMPOSE_PREVIEW_CHROMIUM}
 * or {@code $CHROME_PATH}, else the first of the usual names on {@code PATH} and the usual install
 * locations (Playwright's {@code /opt/pw-browsers/chromium} included).
 */
final class Chromium implements AutoCloseable {

  static final String BINARY_PROPERTY = "composeai.simulator.chromium";

  /** The emulator's alias for the host's loopback, which the app's traffic already gets. */
  static final String HOST_RULES = "MAP 10.0.2.2 127.0.0.1";

  private static final long START_TIMEOUT_MS = 30_000;
  private static final long POLL_MS = 50;

  private static Chromium shared;

  final Process process;
  final Cdp cdp;
  final String version;
  private final File profile;

  private Chromium(Process process, Cdp cdp, String version, File profile) {
    this.process = process;
    this.cdp = cdp;
    this.version = version;
    this.profile = profile;
  }

  /** The simulator's one Chromium, started now if it is not running. */
  static synchronized Chromium shared() throws Exception {
    if (shared != null && shared.process.isAlive() && shared.cdp.isOpen()) return shared;
    File binary = find();
    if (binary == null) {
      throw new IllegalStateException(
          "--browser device needs a Chromium: none found on PATH or in the usual places; set "
              + "COMPOSE_PREVIEW_CHROMIUM or -D"
              + BINARY_PROPERTY);
    }
    Chromium started = launch(binary);
    Runtime.getRuntime().addShutdownHook(new Thread(started::close, "chromium-shutdown"));
    shared = started;
    return started;
  }

  /** The Chromium binary to run, or null when there is none. */
  static File find() {
    List<String> candidates = new ArrayList<>();
    String property = System.getProperty(BINARY_PROPERTY);
    if (property != null && !property.isBlank()) return new File(property);
    for (String env : new String[] {"COMPOSE_PREVIEW_CHROMIUM", "CHROME_PATH"}) {
      String value = System.getenv(env);
      if (value != null && !value.isBlank()) return new File(value);
    }
    String path = System.getenv("PATH");
    if (path != null) {
      for (String dir : path.split(File.pathSeparator)) {
        for (String name :
            new String[] {
              "chromium",
              "chromium-browser",
              "google-chrome",
              "google-chrome-stable",
              "chrome",
              "chrome-headless-shell"
            }) {
          candidates.add(new File(dir, name).getPath());
        }
      }
    }
    candidates.add("/opt/pw-browsers/chromium");
    candidates.add("/Applications/Chromium.app/Contents/MacOS/Chromium");
    candidates.add("/Applications/Google Chrome.app/Contents/MacOS/Google Chrome");
    for (String candidate : candidates) {
      File file = new File(candidate);
      if (file.isFile() && file.canExecute()) return file;
    }
    return null;
  }

  /** The command line Chromium is started with, for [profile]; [noSandbox] without its sandbox. */
  static List<String> commandLine(File binary, File profile, boolean noSandbox) {
    List<String> command = new ArrayList<>();
    command.add(binary.getPath());
    command.add("--headless=new");
    command.add("--remote-debugging-port=0");
    command.add("--user-data-dir=" + profile.getPath());
    command.add("--host-resolver-rules=" + HOST_RULES);
    command.add("--no-first-run");
    command.add("--no-default-browser-check");
    command.add("--disable-dev-shm-usage");
    command.add("--disable-background-networking");
    command.add("--hide-scrollbars");
    command.add("--mute-audio");
    // Where Chromium's sandbox cannot start (sandboxUnavailable).
    if (noSandbox) command.add("--no-sandbox");
    command.add("about:blank");
    return command;
  }

  /** AppArmor's switch that keeps unprivileged processes from making user namespaces. */
  static final String USERNS_RESTRICTION = "/proc/sys/kernel/apparmor_restrict_unprivileged_userns";

  /**
   * Whether Chromium's sandbox cannot start here: as root, which Chromium refuses with it on (a
   * container's usual user), or where AppArmor keeps unprivileged processes from making user
   * namespaces ({@code kernel.apparmor_restrict_unprivileged_userns}, on by default since Ubuntu
   * 23.10 and on GitHub's runners), which a browser without the distribution's own AppArmor profile
   * then needs. The pages are the app's own, in a throwaway profile.
   */
  static boolean sandboxUnavailable(String user, String usernsRestriction) {
    return "root".equals(user)
        || "1".equals(usernsRestriction == null ? null : usernsRestriction.trim());
  }

  private static boolean sandboxUnavailable() {
    String restriction = null;
    try {
      restriction = Files.readString(new File(USERNS_RESTRICTION).toPath());
    } catch (IOException | RuntimeException e) {
      // Not Linux, or no AppArmor: nothing restricts it.
    }
    return sandboxUnavailable(System.getProperty("user.name"), restriction);
  }

  /** Starts [binary]; one that exits blaming its sandbox is started once more without it. */
  private static Chromium launch(File binary) throws Exception {
    boolean noSandbox = sandboxUnavailable();
    try {
      return launch(binary, noSandbox);
    } catch (IllegalStateException e) {
      String message = String.valueOf(e.getMessage()).toLowerCase(java.util.Locale.ROOT);
      if (noSandbox || !message.contains("sandbox")) throw e;
      return launch(binary, true);
    }
  }

  private static Chromium launch(File binary, boolean noSandbox) throws Exception {
    File profile = Files.createTempDirectory("simulator-chromium").toFile();
    ProcessBuilder builder = new ProcessBuilder(commandLine(binary, profile, noSandbox));
    File log = new File(profile.getParentFile(), profile.getName() + ".log");
    builder.redirectErrorStream(true).redirectOutput(log);
    // The simulator JVM's library path (host natives' cairo, glib, ...) is not Chromium's, which
    // brings its own: a newer glibc's libraries there stop it loading.
    builder.environment().remove("LD_LIBRARY_PATH");
    builder.environment().remove("LD_PRELOAD");
    Process process;
    try {
      process = builder.start();
    } catch (IOException e) {
      deleteTree(profile);
      throw e;
    }
    File portFile = new File(profile, "DevToolsActivePort");
    CompletableFuture<Void> never = new CompletableFuture<>();
    long waited = 0;
    while (!portFile.isFile() || Files.readAllLines(portFile.toPath()).size() < 2) {
      if (!process.isAlive()) {
        deleteTree(profile);
        throw new IllegalStateException(
            "Chromium "
                + binary
                + " exited ("
                + process.exitValue()
                + "): "
                + tail(log)
                + " (its log: "
                + log
                + ")");
      }
      if (waited > START_TIMEOUT_MS) {
        process.destroyForcibly();
        deleteTree(profile);
        throw new IllegalStateException("Chromium did not open its DevTools port; its log: " + log);
      }
      try {
        never.get(POLL_MS, TimeUnit.MILLISECONDS);
      } catch (java.util.concurrent.TimeoutException e) {
        waited += POLL_MS;
      }
    }
    List<String> lines = Files.readAllLines(portFile.toPath(), StandardCharsets.UTF_8);
    String url = "ws://127.0.0.1:" + lines.get(0).trim() + lines.get(1).trim();
    Cdp cdp = Cdp.connect(url);
    JSONObject version = cdp.call("", "Browser.getVersion", null);
    String product = version.optString("product", "Chrome/0");
    System.err.println("browser: " + product + " at " + url + " (log " + log + ")");
    return new Chromium(process, cdp, product, profile);
  }

  /** The last lines of [log], which say why Chromium exited. */
  private static String tail(File log) {
    try {
      List<String> lines = Files.readAllLines(log.toPath(), StandardCharsets.UTF_8);
      return String.join(" | ", lines.subList(Math.max(0, lines.size() - 3), lines.size()));
    } catch (IOException | RuntimeException e) {
      return "no log";
    }
  }

  /** {@code Chrome/<major>.…} from [product], for a mobile user agent of the same version. */
  static String chromeVersion(String product) {
    int slash = product.indexOf('/');
    return slash < 0 ? "0.0.0.0" : product.substring(slash + 1);
  }

  /** The user agent a phone's Chrome of this version sends. */
  String mobileUserAgent() {
    String major = chromeVersion(version);
    int dot = major.indexOf('.');
    if (dot > 0) major = major.substring(0, dot);
    return String.format(
        Locale.ROOT,
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/%s.0.0.0 Mobile Safari/537.36",
        major);
  }

  @Override
  public void close() {
    try {
      if (cdp.isOpen()) cdp.send("", "Browser.close", null).get(2, TimeUnit.SECONDS);
    } catch (Exception e) {
      // Killed below.
    }
    cdp.close();
    process.destroy();
    try {
      if (!process.waitFor(3, TimeUnit.SECONDS)) process.destroyForcibly();
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
    }
    deleteTree(profile);
  }

  private static void deleteTree(File file) {
    File[] children = file.listFiles();
    if (children != null) for (File child : children) deleteTree(child);
    try {
      Files.deleteIfExists(file.toPath());
    } catch (IOException e) {
      // A file Chromium still holds; the temp directory's cleanup takes it.
    }
  }
}
