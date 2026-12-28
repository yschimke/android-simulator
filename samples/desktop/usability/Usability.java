import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.datatransfer.DataFlavor;
import java.awt.datatransfer.StringSelection;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.awt.image.BufferedImage;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import javax.imageio.ImageIO;

/**
 * Drives `android-simulator --desktop` with real desktop input (java.awt.Robot on the same X
 * server): clicks, typing, the wheel, file dialogs, the clipboard, a resize, and a relaunch. Uses
 * the control channel only to find where things are (`find`) and to read the window's stats.
 *
 * Usage: java Usability.java <cli> <apk> <outDir> [launch: 1, the checks; 2, a relaunch]
 * (`run.sh` runs both, with a stand-in browser and a fresh profile).
 */
public class Usability {
  static Process proc;
  static BufferedWriter in;
  static final Map<Integer, String> replies = new ConcurrentHashMap<>();
  static final BlockingQueue<String> events = new LinkedBlockingQueue<>();
  static int nextId = 1;
  static Robot robot;
  static double scale = 1;
  static int panelX, panelY;
  static Path out;
  static final List<String> results = new ArrayList<>();

  public static void main(String[] args) throws Exception {
    String cli = args[0], apk = args[1];
    out = Paths.get(args[2]);
    Files.createDirectories(out);
    int launch = args.length > 3 ? Integer.parseInt(args[3]) : 1;
    ProcessBuilder pb = new ProcessBuilder(cli, apk, "--desktop", "--control", "stdio", "--links", "ask");
    pb.redirectError(out.resolve("cli-" + launch + ".err").toFile());
    proc = pb.start();
    in = new BufferedWriter(new OutputStreamWriter(proc.getOutputStream(), StandardCharsets.UTF_8));
    Thread pump = new Thread(() -> {
      try (BufferedReader r = new BufferedReader(new InputStreamReader(proc.getInputStream(), StandardCharsets.UTF_8))) {
        String line;
        Pattern id = Pattern.compile("^\\{\"id\":(\\d+),");
        while ((line = r.readLine()) != null) {
          Matcher m = id.matcher(line);
          if (m.find() && !line.contains("\"event\"")) replies.put(Integer.parseInt(m.group(1)), line);
          else if (!line.contains("\"event\":\"logcat\"")) events.add(line);
        }
      } catch (IOException ignored) {}
    });
    pump.setDaemon(true);
    pump.start();
    robot = new Robot();
    long t0 = System.nanoTime();
    awaitEvent("\"event\":\"ready\"", 300);
    record("ready", "launch to ready " + ms(t0) + " ms");
    Thread.sleep(2500);
    String desk = ask("{\"cmd\":\"desktop\"}");
    panelX = intOf(desk, "panelX");
    panelY = intOf(desk, "panelY");
    scale = dblOf(desk, "scale");
    record("window", desk);
    shot("01-start-" + launch);

    if (launch == 2) {
      String launches = ask("{\"cmd\":\"find\",\"textContains\":\"Launches\"}");
      record("profile", "after relaunch: " + textOf(launches));
      finish();
      return;
    }

    // ---- latency: a key typed to its glyph on the screen --------------------------------------
    int[] field = bounds(ask("{\"cmd\":\"find\",\"cls\":\"EditText\"}"));
    click(field);
    Thread.sleep(800);
    List<Double> keys = new ArrayList<>();
    Rectangle fieldRect = screenRect(field);
    for (int i = 0; i < 15; i++) {
      BufferedImage before = robot.createScreenCapture(fieldRect);
      long t = System.nanoTime();
      robot.keyPress(KeyEvent.VK_A + (i % 26));
      robot.keyRelease(KeyEvent.VK_A + (i % 26));
      keys.add(untilChanged(fieldRect, before, t));
      Thread.sleep(150);
    }
    record("latency.key", stats(keys));
    List<Double> fast = new ArrayList<>();
    for (int i = 0; i < 10; i++) {
      BufferedImage before = robot.createScreenCapture(fieldRect);
      long t = System.nanoTime();
      tap(KeyEvent.VK_A + i);
      fast.add(untilChanged(fieldRect, before, t));
    }
    record("latency.key.fastTyping", stats(fast));
    // Clear it: select all and delete, through the Ctrl+A shortcut and Backspace.
    robot.keyPress(KeyEvent.VK_CONTROL); tap(KeyEvent.VK_A); robot.keyRelease(KeyEvent.VK_CONTROL);
    Thread.sleep(300);
    tap(KeyEvent.VK_BACK_SPACE);
    Thread.sleep(500);
    record("keys.ctrlA+backspace", "field now '" + textOf(ask("{\"cmd\":\"find\",\"cls\":\"EditText\"}")) + "'");
    typeText("hello desktop");
    Thread.sleep(800);
    record("typing", "field now '" + textOf(ask("{\"cmd\":\"find\",\"cls\":\"EditText\"}")) + "'");

    // ---- latency: a click to the app's answer on the screen -------------------------------------
    List<Double> clicks = new ArrayList<>();
    int[] status = bounds(ask("{\"cmd\":\"find\",\"textContains\":\"Status\"}"));
    Rectangle statusRect = screenRect(new int[] {status[0], status[1], status[0] + 900, status[3]});
    for (int i = 0; i < 6; i++) {
      // Alternate Copy and Paste, so each click changes the status line.
      int[] button = bounds(ask("{\"cmd\":\"find\",\"text\":\"" + (i % 2 == 0 ? "Copy" : "Paste") + "\"}"));
      BufferedImage before = robot.createScreenCapture(statusRect);
      long t = System.nanoTime();
      click(button);
      clicks.add(untilChanged(statusRect, before, t));
      Thread.sleep(300);
    }
    record("latency.click", stats(clicks));

    // ---- clipboard: the app's Copy reaches the host -------------------------------------------
    click(bounds(ask("{\"cmd\":\"find\",\"text\":\"Copy\"}")));
    Thread.sleep(800);
    record("clipboard.appToHost", "host clipboard '" + hostClipboard() + "'");
    // ...and the host's text pastes into the app with Ctrl+V.
    setHostClipboard("from the host");
    click(bounds(ask("{\"cmd\":\"find\",\"cls\":\"EditText\"}")));
    Thread.sleep(300);
    robot.keyPress(KeyEvent.VK_CONTROL); tap(KeyEvent.VK_A); robot.keyRelease(KeyEvent.VK_CONTROL);
    Thread.sleep(200);
    robot.keyPress(KeyEvent.VK_CONTROL); tap(KeyEvent.VK_V); robot.keyRelease(KeyEvent.VK_CONTROL);
    Thread.sleep(1000);
    record("clipboard.hostToApp", "field now '" + textOf(ask("{\"cmd\":\"find\",\"cls\":\"EditText\"}")) + "'");
    // Shift extends a selection: the last word, selected from the end and copied. At a person's
    // pace: keys a Robot fires within one frame outrun the sample's text field (its state is a
    // String, updated on recomposition), as no keyboard does.
    tap(KeyEvent.VK_END);
    Thread.sleep(50);
    robot.keyPress(KeyEvent.VK_SHIFT);
    for (int i = 0; i < 4; i++) {
      tap(KeyEvent.VK_LEFT);
      Thread.sleep(50);
    }
    robot.keyRelease(KeyEvent.VK_SHIFT);
    robot.keyPress(KeyEvent.VK_CONTROL); tap(KeyEvent.VK_C); robot.keyRelease(KeyEvent.VK_CONTROL);
    Thread.sleep(1000);
    record("keys.shiftSelect", "host clipboard '" + hostClipboard() + "', the app's "
        + textOf(ask("{\"cmd\":\"clipboard\"}")));

    // ---- links out ------------------------------------------------------------------------------
    click(bounds(ask("{\"cmd\":\"find\",\"text\":\"Open website\"}")));
    Thread.sleep(1500);
    shot("02-link-confirm");
    tap(KeyEvent.VK_ENTER); // OK on the confirmation
    Thread.sleep(1500);
    click(bounds(ask("{\"cmd\":\"find\",\"text\":\"Email\"}")));
    Thread.sleep(1500);
    record("links", "opener log: " + readOr(System.getenv("OPENER_LOG")));
    shot("03-after-links");

    // ---- share text -----------------------------------------------------------------------------
    setHostClipboard("");
    click(bounds(ask("{\"cmd\":\"find\",\"text\":\"Share text\"}")));
    Thread.sleep(1000);
    record("share", "host clipboard '" + hostClipboard() + "'");

    // ---- open a host file -----------------------------------------------------------------------
    Path picked = out.resolve("a picked file.txt");
    Files.writeString(picked, "a file on the host\n");
    click(bounds(ask("{\"cmd\":\"find\",\"text\":\"Open file\"}")));
    Thread.sleep(2000);
    shot("04-open-dialog");
    pastePath(picked.toAbsolutePath().toString());
    Thread.sleep(1500);
    record("open", textOf(ask("{\"cmd\":\"find\",\"textContains\":\"Status\"}")));

    // ---- save to a host file --------------------------------------------------------------------
    Path saved = out.resolve("saved by app.txt");
    Files.deleteIfExists(saved);
    click(bounds(ask("{\"cmd\":\"find\",\"text\":\"Save file\"}")));
    Thread.sleep(2000);
    shot("05-save-dialog");
    pastePath(saved.toAbsolutePath().toString());
    Thread.sleep(2500);
    record("save", textOf(ask("{\"cmd\":\"find\",\"textContains\":\"Status\"}")) + " | host file: "
        + (Files.exists(saved) ? Files.readString(saved).trim() : "(missing)"));

    // ---- the wheel ------------------------------------------------------------------------------
    int[] row = bounds(ask("{\"cmd\":\"find\",\"text\":\"Row 1\"}"));
    robot.mouseMove(sx(row[0] + 20), sy(row[1] + 5));
    Rectangle listRect = screenRect(new int[] {row[0], row[1], row[0] + 300, row[3]});
    List<Double> wheel = new ArrayList<>();
    for (int i = 0; i < 5; i++) {
      BufferedImage before = robot.createScreenCapture(listRect);
      long t = System.nanoTime();
      robot.mouseWheel(2);
      wheel.add(untilChanged(listRect, before, t));
      Thread.sleep(300);
    }
    record("latency.wheel", stats(wheel));
    record("wheel", "Row 0 visible after scrolling: " + !textOf(ask("{\"cmd\":\"find\",\"text\":\"Row 0\"}")).isEmpty()
        + "; first rows now " + textOf(ask("{\"cmd\":\"find\",\"textContains\":\"Row 1\"}")));
    shot("06-scrolled");

    // ---- frame rate while the spinner turns, and the idle cost ---------------------------------
    robot.mouseMove(10, 10);
    Thread.sleep(2500);
    record("frames", ask("{\"cmd\":\"desktop\"}"));

    // ---- resize: a wide window, then back -------------------------------------------------------
    long r0 = System.nanoTime();
    ask("{\"cmd\":\"desktop\",\"size\":{\"widthDp\":1000,\"heightDp\":640}}");
    String window = "";
    for (int i = 0; i < 100; i++) {
      window = textOf(ask("{\"cmd\":\"find\",\"textContains\":\"Window:\"}"));
      if (window.contains("1000x")) break;
      Thread.sleep(50);
    }
    record("resize", "to 1000x640dp: app says '" + window + "' after " + ms(r0) + " ms");
    Thread.sleep(800);
    shot("07-wide");

    // ---- close: saves the app's data ------------------------------------------------------------
    long c0 = System.nanoTime();
    ask("{\"cmd\":\"desktop\",\"close\":true}");
    proc.waitFor(60, TimeUnit.SECONDS);
    record("close", "exit " + proc.exitValue() + " after " + ms(c0) + " ms");
    finish();
  }

  // ---- helpers ----------------------------------------------------------------------------------

  static void finish() throws Exception {
    if (proc.isAlive()) {
      ask("{\"cmd\":\"desktop\",\"close\":true}");
      proc.waitFor(60, TimeUnit.SECONDS);
    }
    Files.write(out.resolve("results.txt"), results, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    System.exit(0);
  }

  static void record(String name, String value) {
    String line = name + ": " + value;
    System.out.println(line);
    results.add(line);
  }

  static String ask(String json) throws Exception {
    int id;
    synchronized (Usability.class) { id = nextId++; }
    String line = "{\"id\":" + id + "," + json.substring(1);
    in.write(line);
    in.newLine();
    in.flush();
    long end = System.currentTimeMillis() + 60_000;
    while (System.currentTimeMillis() < end) {
      String r = replies.remove(id);
      if (r != null) return r;
      Thread.sleep(5);
    }
    throw new IllegalStateException("no reply to " + json);
  }

  static void awaitEvent(String marker, int seconds) throws Exception {
    long end = System.currentTimeMillis() + seconds * 1000L;
    while (System.currentTimeMillis() < end) {
      String e = events.poll(1, TimeUnit.SECONDS);
      if (e != null && e.contains(marker)) return;
      if (!proc.isAlive()) throw new IllegalStateException("exited " + proc.exitValue());
    }
    throw new IllegalStateException("no " + marker);
  }

  static int[] bounds(String reply) {
    Matcher m = Pattern.compile("\"bounds\":\\[(\\d+),(\\d+),(\\d+),(\\d+)\\]").matcher(reply);
    if (!m.find()) throw new IllegalStateException("no node: " + reply);
    return new int[] {Integer.parseInt(m.group(1)), Integer.parseInt(m.group(2)), Integer.parseInt(m.group(3)), Integer.parseInt(m.group(4))};
  }

  static String textOf(String reply) {
    List<String> texts = new ArrayList<>();
    Matcher m = Pattern.compile("\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"").matcher(reply);
    while (m.find()) texts.add(m.group(1));
    return String.join(" | ", texts);
  }

  static int intOf(String json, String key) {
    Matcher m = Pattern.compile("\"" + key + "\":(-?\\d+)").matcher(json);
    return m.find() ? Integer.parseInt(m.group(1)) : 0;
  }

  static double dblOf(String json, String key) {
    Matcher m = Pattern.compile("\"" + key + "\":(-?[\\d.]+)").matcher(json);
    return m.find() ? Double.parseDouble(m.group(1)) : 1;
  }

  static int sx(int deviceX) { return panelX + (int) Math.round(deviceX / scale); }
  static int sy(int deviceY) { return panelY + (int) Math.round(deviceY / scale); }

  static Rectangle screenRect(int[] b) {
    return new Rectangle(sx(b[0]), sy(b[1]), Math.max(1, sx(b[2]) - sx(b[0])), Math.max(1, sy(b[3]) - sy(b[1])));
  }

  static void click(int[] b) throws Exception {
    robot.mouseMove(sx((b[0] + b[2]) / 2), sy((b[1] + b[3]) / 2));
    robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
    robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
  }

  static void tap(int key) {
    robot.keyPress(key);
    robot.keyRelease(key);
  }

  static void typeText(String text) throws Exception {
    for (char c : text.toCharArray()) {
      if (c == ' ') tap(KeyEvent.VK_SPACE);
      else tap(KeyEvent.getExtendedKeyCodeForChar(c));
      Thread.sleep(30);
    }
  }

  /** A path into the focused file dialog: through the clipboard, then Enter. */
  static void pastePath(String path) throws Exception {
    setHostClipboard(path);
    robot.keyPress(KeyEvent.VK_CONTROL); tap(KeyEvent.VK_A); robot.keyRelease(KeyEvent.VK_CONTROL);
    robot.keyPress(KeyEvent.VK_CONTROL); tap(KeyEvent.VK_V); robot.keyRelease(KeyEvent.VK_CONTROL);
    Thread.sleep(300);
    tap(KeyEvent.VK_ENTER);
  }

  static double untilChanged(Rectangle rect, BufferedImage before, long startNanos) throws Exception {
    long end = startNanos + 3_000_000_000L;
    while (System.nanoTime() < end) {
      BufferedImage now = robot.createScreenCapture(rect);
      if (!same(before, now)) return (System.nanoTime() - startNanos) / 1e6;
      Thread.sleep(1);
    }
    return -1;
  }

  static boolean same(BufferedImage a, BufferedImage b) {
    for (int y = 0; y < a.getHeight(); y++)
      for (int x = 0; x < a.getWidth(); x++) if (a.getRGB(x, y) != b.getRGB(x, y)) return false;
    return true;
  }

  static String stats(List<Double> values) {
    List<Double> ok = new ArrayList<>();
    for (double v : values) if (v >= 0) ok.add(v);
    Collections.sort(ok);
    if (ok.isEmpty()) return "no change seen in " + values.size() + " tries";
    return String.format("median %.1f ms, p90 %.1f ms, min %.1f, max %.1f (%d of %d seen)",
        ok.get(ok.size() / 2), ok.get(Math.min(ok.size() - 1, ok.size() * 9 / 10)), ok.get(0), ok.get(ok.size() - 1), ok.size(), values.size());
  }

  static String hostClipboard() {
    try {
      return (String) Toolkit.getDefaultToolkit().getSystemClipboard().getData(DataFlavor.stringFlavor);
    } catch (Exception e) {
      return "(" + e + ")";
    }
  }

  static void setHostClipboard(String text) {
    Toolkit.getDefaultToolkit().getSystemClipboard().setContents(new StringSelection(text), null);
  }

  static String readOr(String path) {
    try {
      return path == null ? "(none)" : Files.readString(Paths.get(path)).trim().replace('\n', ';');
    } catch (IOException e) {
      return "(" + e.getMessage() + ")";
    }
  }

  static long ms(long startNanos) { return (System.nanoTime() - startNanos) / 1_000_000; }

  static void shot(String name) throws IOException {
    Rectangle screen = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
    ImageIO.write(robot.createScreenCapture(screen), "png", out.resolve(name + ".png").toFile());
  }
}
