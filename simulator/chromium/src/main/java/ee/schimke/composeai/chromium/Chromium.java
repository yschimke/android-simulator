package ee.schimke.composeai.chromium;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;

/**
 * A Chromium (or Chrome, or Edge) of the host's, started for the simulator's browsers and driven
 * over its DevTools protocol ({@link #cdp}): {@code --browser host}'s window or headless browser,
 * and the engine of {@code --browser device}'s pages.
 *
 * <p>Each launch has a profile of its own in a temporary directory, deleted when the browser ends
 * or fails to start; DevTools on a loopback port the OS picks ({@code --remote-debugging-port=0},
 * read back from the profile's {@code DevToolsActivePort}); and the device's alias for the host,
 * {@code 10.0.2.2}, mapped to {@code 127.0.0.1} ({@code --host-resolver-rules}), as the simulator
 * maps it for the app's own traffic. It runs without the launching JVM's {@code LD_LIBRARY_PATH}
 * and {@code LD_PRELOAD}, and without its sandbox where that cannot start ({@link
 * #sandboxUnavailable}); one that exits blaming its sandbox anyway is started once more without
 * it. A failure to start says why with the end of Chromium's own log.
 *
 * <p>The binary is found by {@link ChromiumFinder}.
 */
public final class Chromium implements AutoCloseable {

  /** {@code -Dcomposeai.simulator.chromium}: the Chromium binary, ahead of everything else. */
  public static final String BINARY_PROPERTY = ChromiumFinder.BINARY_PROPERTY;

  /** {@code $COMPOSE_PREVIEW_CHROMIUM}: the Chromium binary. */
  public static final String BINARY_ENV = ChromiumFinder.BINARY_ENV;

  /** The emulator's alias for the host's loopback, which the app's traffic already gets. */
  public static final String HOST_RULES = "MAP 10.0.2.2 127.0.0.1";

  /** AppArmor's switch that keeps unprivileged processes from making user namespaces. */
  public static final String USERNS_RESTRICTION =
      "/proc/sys/kernel/apparmor_restrict_unprivileged_userns";

  /**
   * How long Chromium has to open its DevTools port. Generous, because a first start on a fresh
   * machine reads the whole browser from a cold disk: on GitHub's runners that first start took 8
   * to 32 s (its main thread waiting on page reads), and every later one well under a second.
   */
  public static final long START_TIMEOUT_MS = 90_000;

  /** A headless browser's window: a desktop's, for pages laid out as on one. */
  static final String HEADLESS_WINDOW = "1280,900";

  /** The launching process's library paths, which are not Chromium's. */
  static final List<String> LIBRARY_PATH_VARIABLES =
      List.of("LD_LIBRARY_PATH", "LD_PRELOAD", "DYLD_LIBRARY_PATH", "DYLD_INSERT_LIBRARIES");

  private static final long POLL_MS = 50;
  private static final long STOP_GRACE_MS = 3_000;
  private static final int LOG_TAIL_CHARS = 2_000;

  private static Chromium shared;

  /** The browser's process. */
  public final Process process;

  /** The browser-wide DevTools connection. */
  public final Cdp cdp;

  /** {@code Browser.getVersion}'s {@code product}: {@code Chrome/<version>}. */
  public final String version;

  /** The binary that runs. */
  public final File binary;

  /** Whether it has no window. */
  public final boolean headless;

  /** The browser's DevTools endpoint, {@code ws://127.0.0.1:<port>/devtools/browser/<id>}. */
  public final String webSocketUrl;

  /** Chromium's output, deleted with the profile when it ends. */
  public final File log;

  private final File dir;

  private Chromium(
      Process process,
      Cdp cdp,
      String version,
      File binary,
      boolean headless,
      String webSocketUrl,
      File log,
      File dir) {
    this.process = process;
    this.cdp = cdp;
    this.version = version;
    this.binary = binary;
    this.headless = headless;
    this.webSocketUrl = webSocketUrl;
    this.log = log;
    this.dir = dir;
  }

  /**
   * This JVM's one headless Chromium, started now if it is not running, and closed when the JVM
   * exits: the device browser's engine.
   */
  public static synchronized Chromium shared() throws Exception {
    if (shared != null && shared.isAlive()) return shared;
    File binary = ChromiumFinder.find(true);
    if (binary == null) {
      throw new IllegalStateException(
          "--browser device needs a Chromium: none found on PATH or in the usual places; set "
              + BINARY_ENV
              + " or -D"
              + BINARY_PROPERTY);
    }
    Chromium started = launch(binary, true);
    Runtime.getRuntime().addShutdownHook(new Thread(started::close, "chromium-shutdown"));
    System.err.println(
        "browser: " + started.version + " at " + started.webSocketUrl + " (log " + started.log + ")");
    shared = started;
    return started;
  }

  /** The Chromium binary to run ({@link ChromiumFinder}), or null when there is none. */
  public static File find() {
    return ChromiumFinder.find();
  }

  /** Whether it still runs and answers. */
  public boolean isAlive() {
    return process.isAlive() && cdp.isOpen();
  }

  /**
   * Starts [binary] and connects to its DevTools; headless when [headless] (always, for a {@code
   * chrome-headless-shell}). One that exits before it opens DevTools is started once more: without
   * its sandbox when it blamed the sandbox, else as before, since a start can die of a passing
   * cause (a busy machine's GPU or shared-memory setup) and an exit leaves nothing behind. One that
   * hangs past {@link #START_TIMEOUT_MS} is not tried again.
   */
  public static Chromium launch(File binary, boolean headless) throws Exception {
    boolean noSandbox = sandboxUnavailable();
    try {
      return launch(binary, headless, noSandbox);
    } catch (Exited e) {
      String message = String.valueOf(e.getMessage()).toLowerCase(Locale.ROOT);
      return launch(binary, headless, noSandbox || message.contains("sandbox"));
    }
  }

  /** Chromium exited before it opened DevTools: {@link #launch(File, boolean)} tries once more. */
  private static final class Exited extends IllegalStateException {
    Exited(String message) {
      super(message);
    }
  }

  /** The command line Chromium is started with, for [profile]; [noSandbox] without its sandbox. */
  public static List<String> commandLine(
      File binary, File profile, boolean headless, boolean noSandbox) {
    List<String> command = new ArrayList<>();
    command.add(binary.getPath());
    command.add("--remote-debugging-port=0");
    command.add("--user-data-dir=" + profile.getPath());
    command.add("--host-resolver-rules=" + HOST_RULES);
    command.add("--no-first-run");
    command.add("--no-default-browser-check");
    command.add("--disable-background-networking");
    command.add("--disable-sync");
    command.add("--disable-dev-shm-usage");
    command.add("--password-store=basic");
    command.add("--use-mock-keychain");
    command.add("--mute-audio");
    if (headless || ChromiumFinder.isHeadlessShell(binary)) {
      command.add("--headless=new");
      command.add("--window-size=" + HEADLESS_WINDOW);
      command.add("--hide-scrollbars");
    }
    // Where Chromium's sandbox cannot start (sandboxUnavailable).
    if (noSandbox) command.add("--no-sandbox");
    command.add("about:blank");
    return command;
  }

  /**
   * Whether Chromium's sandbox cannot start here: as root, which Chromium refuses with it on (a
   * container's usual user), or where AppArmor keeps unprivileged processes from making user
   * namespaces ({@code kernel.apparmor_restrict_unprivileged_userns}, on by default since Ubuntu
   * 23.10 and on GitHub's runners), which a browser without the distribution's own AppArmor profile
   * then needs. The pages are the app's own, in a throwaway profile.
   */
  public static boolean sandboxUnavailable(String user, String usernsRestriction) {
    return "root".equals(user)
        || "1".equals(usernsRestriction == null ? null : usernsRestriction.trim());
  }

  /** {@link #sandboxUnavailable(String, String)} for this process's user and kernel. */
  public static boolean sandboxUnavailable() {
    String restriction = null;
    try {
      restriction = Files.readString(new File(USERNS_RESTRICTION).toPath());
    } catch (IOException | RuntimeException e) {
      // Not Linux, or no AppArmor: nothing restricts it.
    }
    return sandboxUnavailable(System.getProperty("user.name"), restriction);
  }

  private static Chromium launch(File binary, boolean headless, boolean noSandbox)
      throws Exception {
    boolean windowless = headless || ChromiumFinder.isHeadlessShell(binary);
    File dir = Files.createTempDirectory("simulator-chromium").toFile();
    File profile = new File(dir, "profile");
    File log = new File(dir, "chromium.log");
    Process process = null;
    try {
      if (!profile.mkdirs()) throw new IOException("cannot make " + profile);
      ProcessBuilder builder =
          new ProcessBuilder(commandLine(binary, profile, windowless, noSandbox))
              .redirectErrorStream(true)
              .redirectOutput(log);
      // The launching JVM's libraries (the simulator's host natives' cairo and glib, a toolkit's)
      // are not Chromium's, which brings its own: a newer glib on the path stops it loading.
      Map<String, String> environment = builder.environment();
      for (String variable : LIBRARY_PATH_VARIABLES) environment.remove(variable);
      process = builder.start();
      process.getOutputStream().close();
      String url = awaitDevTools(binary, process, new File(profile, "DevToolsActivePort"), log);
      Cdp cdp = Cdp.connect(url);
      try {
        JSONObject version = cdp.call("", "Browser.getVersion", null);
        String product = version.optString("product", "Chrome/0");
        return new Chromium(process, cdp, product, binary, windowless, url, log, dir);
      } catch (RuntimeException e) {
        cdp.close();
        throw e;
      }
    } catch (Exception | Error e) {
      if (process != null) stop(process);
      deleteTree(dir);
      throw e;
    }
  }

  /** Waits for [portFile] and returns the browser's DevTools endpoint; fails with the log's end. */
  private static String awaitDevTools(File binary, Process process, File portFile, File log)
      throws Exception {
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(START_TIMEOUT_MS);
    while (true) {
      List<String> lines = readLines(portFile);
      if (lines.size() >= 2 && isPort(lines.get(0))) {
        return "ws://127.0.0.1:" + lines.get(0).trim() + lines.get(1).trim();
      }
      if (!process.isAlive()) {
        throw new Exited(
            "Chromium " + binary + " exited (" + process.exitValue() + "): " + tail(log));
      }
      if (System.nanoTime() > deadline) {
        throw new IllegalStateException(
            "Chromium "
                + binary
                + " did not open DevTools in "
                + START_TIMEOUT_MS / 1000
                + " s: "
                + tail(log));
      }
      process.waitFor(POLL_MS, TimeUnit.MILLISECONDS);
    }
  }

  private static List<String> readLines(File file) {
    try {
      return file.isFile() ? Files.readAllLines(file.toPath(), StandardCharsets.UTF_8) : List.of();
    } catch (IOException | RuntimeException e) {
      return List.of();
    }
  }

  private static boolean isPort(String line) {
    String text = line.trim();
    if (text.isEmpty()) return false;
    for (int i = 0; i < text.length(); i++) if (!Character.isDigit(text.charAt(i))) return false;
    return true;
  }

  /** The end of [log], which says why Chromium exited. */
  static String tail(File log) {
    try {
      String text = Files.readString(log.toPath(), StandardCharsets.UTF_8).trim();
      if (text.isEmpty()) return "(its log is empty)";
      return text.length() > LOG_TAIL_CHARS
          ? "…" + text.substring(text.length() - LOG_TAIL_CHARS)
          : text;
    } catch (IOException | RuntimeException e) {
      return "(no log)";
    }
  }

  /** {@code <version>} of {@code Chrome/<version>} ([product]). */
  public static String chromeVersion(String product) {
    int slash = product.indexOf('/');
    return slash < 0 ? "0.0.0.0" : product.substring(slash + 1);
  }

  /** The user agent a phone's Chrome of this version sends. */
  public String mobileUserAgent() {
    String major = chromeVersion(version);
    int dot = major.indexOf('.');
    if (dot > 0) major = major.substring(0, dot);
    return String.format(
        Locale.ROOT,
        "Mozilla/5.0 (Linux; Android 10; K) AppleWebKit/537.36 (KHTML, like Gecko) "
            + "Chrome/%s.0.0.0 Mobile Safari/537.36",
        major);
  }

  /** Ends the browser, its child processes too, and deletes its profile. */
  @Override
  public void close() {
    try {
      if (cdp.isOpen()) cdp.send("", "Browser.close", null).get(2, TimeUnit.SECONDS);
    } catch (Exception e) {
      // Stopped below.
    }
    cdp.close();
    stop(process);
    deleteTree(dir);
  }

  private static void stop(Process process) {
    List<ProcessHandle> children = process.toHandle().descendants().toList();
    children.forEach(ProcessHandle::destroy);
    process.destroy();
    try {
      if (!process.waitFor(STOP_GRACE_MS, TimeUnit.MILLISECONDS)) {
        children.forEach(ProcessHandle::destroyForcibly);
        process.destroyForcibly();
        process.waitFor(STOP_GRACE_MS, TimeUnit.MILLISECONDS);
      }
    } catch (InterruptedException e) {
      process.destroyForcibly();
      Thread.currentThread().interrupt();
    }
  }

  static void deleteTree(File file) {
    File[] children = file.listFiles();
    if (children != null) {
      Arrays.sort(children, Comparator.comparing(File::getName));
      for (File child : children) {
        if (Files.isSymbolicLink(child.toPath())) {
          child.delete();
        } else {
          deleteTree(child);
        }
      }
    }
    try {
      Files.deleteIfExists(file.toPath());
    } catch (IOException e) {
      // A file Chromium still holds; the temp directory's cleanup takes it.
    }
  }
}
