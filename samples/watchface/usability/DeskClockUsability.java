import java.awt.MouseInfo;
import java.awt.Point;
import java.awt.Rectangle;
import java.awt.Robot;
import java.awt.Toolkit;
import java.awt.event.InputEvent;
import java.awt.event.KeyEvent;
import java.io.*;
import java.nio.charset.StandardCharsets;
import java.nio.file.*;
import java.util.*;
import java.util.concurrent.*;
import java.util.regex.*;
import javax.imageio.ImageIO;

/**
 * Drives `android-simulator open <face.apk>`, the desk clock, with real desktop input
 * (java.awt.Robot on the same X server): a click on the complication, the wheel, a drag, the pointer
 * leaving (ambient) and coming back (awake), the right-click menu's "Ambient now", and a click in
 * ambient that only wakes. Measures the simulator's and the shell's CPU awake and in ambient. Uses
 * the control channel only to find the window and to read events.
 *
 * Usage: java DeskClockUsability.java <cli> <apk> <outDir> <launch: 1 the checks; 2 a relaunch; 3
 * stills>
 */
public class DeskClockUsability {
  static Process proc;
  static BufferedWriter in;
  static final Map<Integer, String> replies = new ConcurrentHashMap<>();
  static final BlockingQueue<String> events = new LinkedBlockingQueue<>();
  static int nextId = 1;
  static Robot robot;
  static Path out;
  static final List<String> results = new ArrayList<>();
  static final int AMBIENT_AFTER = 6;

  public static void main(String[] args) throws Exception {
    String cli = args[0], apk = args[1];
    out = Paths.get(args[2]);
    Files.createDirectories(out);
    int launch = Integer.parseInt(args[3]);
    List<String> command = new ArrayList<>(List.of(cli, "open", apk, "--control", "stdio"));
    if (launch == 3) {
      command.addAll(List.of("--still", out.resolve("still.png").toString(), "--still-every", "5", "--still-size", "200"));
    } else {
      // A place for the weather, whatever this host's time zone (a container's is UTC: none).
      command.addAll(List.of("--ambient-after", "" + AMBIENT_AFTER, "--weather", "51.5,-0.12"));
    }
    ProcessBuilder pb = new ProcessBuilder(command);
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
          else if (line.contains("\"event\":\"logcat\"")) {
            if (line.contains("DeskClockSample")) events.add(line);
          } else events.add(line);
        }
      } catch (IOException ignored) {}
    });
    pump.setDaemon(true);
    pump.start();
    long t0 = System.nanoTime();
    awaitEvent("\"event\":\"ready\"", 300);
    record("ready", "launch to ready " + ms(t0) + " ms");
    String bound = awaitEvent("\"state\":\"complicationData\"", 60);
    record("complication.bound", "the face's own source, unasked: " + str(bound, "text") + " after " + ms(t0) + " ms");

    if (launch == 3) {
      stills();
      return;
    }
    robot = new Robot();
    Thread.sleep(2000);
    String desk = ask("{\"cmd\":\"desktop\"}");
    record("window", desk.replaceAll(".*\"result\":", ""));
    int x = intOf(desk, "panelX"), y = intOf(desk, "panelY"), size = intOf(desk, "sizePt");
    shot("01-face-" + launch, x, y, size);

    if (launch == 2) {
      record("relaunch", "the window at " + x + "," + y + ", " + size + " pt across");
      finish();
      return;
    }

    // ---- a click on the complication fires its tap action -------------------------------------
    events.clear();
    long c0 = System.nanoTime();
    click(x + size / 2, y + (int) (size * 0.72));
    String tap = awaitEvent("\"state\":\"complicationTap\"", 10);
    String data = awaitEvent("1 taps", 10);
    record("click.complication", "tapped " + str(tap, "tapped") + ", the face shows '" + str(data, "text") + "' " + ms(c0) + " ms after the click");
    Thread.sleep(1200);
    shot("02-tapped", x, y, size);

    // ---- the wheel sizes it about its centre -----------------------------------------------------
    robot.mouseMove(x + size / 2, y + size / 2);
    Thread.sleep(200);
    robot.mouseWheel(-3);
    Thread.sleep(800);
    desk = ask("{\"cmd\":\"desktop\"}");
    int bigger = intOf(desk, "sizePt");
    record("wheel", size + " -> " + bigger + " pt, window now at " + intOf(desk, "panelX") + "," + intOf(desk, "panelY"));
    x = intOf(desk, "panelX");
    y = intOf(desk, "panelY");
    size = bigger;

    // ---- a drag moves it, and is not a tap ------------------------------------------------------
    events.clear();
    robot.mouseMove(x + size / 2, y + size / 4);
    robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
    for (int i = 1; i <= 10; i++) {
      robot.mouseMove(x + size / 2 - 15 * i, y + size / 4 + 8 * i);
      Thread.sleep(20);
    }
    robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
    Thread.sleep(800);
    desk = ask("{\"cmd\":\"desktop\"}");
    record("drag", "from " + x + "," + y + " to " + intOf(desk, "panelX") + "," + intOf(desk, "panelY") + "; taps fired: " + count("complicationTap"));
    x = intOf(desk, "panelX");
    y = intOf(desk, "panelY");
    shot("03-moved-and-bigger", x, y, size);

    // ---- awake CPU, the pointer over the face -----------------------------------------------------
    robot.mouseMove(x + size / 2, y + size / 2);
    Thread.sleep(20_000);
    record("cpu.awake", cpu(20));

    // ---- looking away: ambient --------------------------------------------------------------------
    events.clear();
    long a0 = System.nanoTime();
    robot.mouseMove(5, 5);
    String amb = awaitEvent("\"state\":\"ambient\"", AMBIENT_AFTER + 10);
    record("idle.ambient", "ambient " + ms(a0) + " ms after the pointer left (--ambient-after " + AMBIENT_AFTER + "), frameMs " + intOf(amb, "frameMs"));
    Thread.sleep(3000);
    shot("04-ambient", x, y, size);
    Thread.sleep(20_000);
    record("cpu.ambient", cpu(30));

    // ---- hover wakes ------------------------------------------------------------------------------
    events.clear();
    long h0 = System.nanoTime();
    robot.mouseMove(x + size / 2, y + size / 3);
    String on = awaitEvent("\"state\":\"on\"", 10);
    record("hover.wakes", "on " + ms(h0) + " ms after the pointer came over the face, frameMs " + intOf(on, "frameMs"));
    Thread.sleep(1500);

    // ---- the menu's Complications: slot 3 (right) to the next sunrise or sunset -----------------
    robot.mouseMove(x + size / 2, y + size / 3);
    robot.mousePress(InputEvent.BUTTON3_DOWN_MASK);
    robot.mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
    Thread.sleep(800);
    // Size, Style, Complications: open it, down to the third slot, open it.
    for (int i = 0; i < 3; i++) key(KeyEvent.VK_DOWN);
    key(KeyEvent.VK_RIGHT);
    Thread.sleep(300);
    key(KeyEvent.VK_DOWN);
    key(KeyEvent.VK_DOWN);
    key(KeyEvent.VK_RIGHT);
    Thread.sleep(300);
    shot("06-complications-menu", x - 10, y - 10, size + 420);
    // Face default, None, Taps (this face), Weather here, Sunrise / sunset.
    for (int i = 0; i < 4; i++) key(KeyEvent.VK_DOWN);
    key(KeyEvent.VK_ENTER);
    Thread.sleep(2500);
    String complications = ask("{\"cmd\":\"desktop\"}");
    record("menu.complication", "slot 3 now " + slotOf(complications, 3) + "; slot 2 still " + slotOf(complications, 2));
    shot("07-sun", x, y, size);
    Thread.sleep(1000);

    // ---- the menu's Style: the accent to Rose ---------------------------------------------------
    robot.mouseMove(x + size / 2, y + size / 3);
    robot.mousePress(InputEvent.BUTTON3_DOWN_MASK);
    robot.mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
    Thread.sleep(800);
    // Size, Style: open it; Accent: open it; Amber, Teal, Rose.
    for (int i = 0; i < 2; i++) key(KeyEvent.VK_DOWN);
    key(KeyEvent.VK_RIGHT);
    Thread.sleep(300);
    key(KeyEvent.VK_RIGHT);
    Thread.sleep(300);
    shot("08-style-menu", x - 10, y - 10, size + 420);
    for (int i = 0; i < 2; i++) key(KeyEvent.VK_DOWN);
    key(KeyEvent.VK_ENTER);
    Thread.sleep(2500);
    String styled = ask("{\"cmd\":\"desktop\"}");
    Matcher accent = Pattern.compile("\"id\":\"accent\",\"name\":\"[^\"]*\",\"kind\":\"[A-Z]*\",\"value\":\"([^\"]*)\"").matcher(styled);
    record("menu.style", "accent now " + (accent.find() ? accent.group(1) : "?"));
    shot("09-rose", x, y, size);
    Thread.sleep(1000);

    // ---- the menu's "Ambient now", then a click only wakes ---------------------------------------
    events.clear();
    robot.mouseMove(x + size / 2, y + size / 3);
    robot.mousePress(InputEvent.BUTTON3_DOWN_MASK);
    robot.mouseRelease(InputEvent.BUTTON3_DOWN_MASK);
    Thread.sleep(800);
    shot("05-menu", x - 10, y - 10, size + 200);
    // Size, Style, Complications, Always on top, Ambient now.
    for (int i = 0; i < 5; i++) key(KeyEvent.VK_DOWN);
    key(KeyEvent.VK_ENTER);
    awaitEvent("\"state\":\"ambient\"", 10);
    Thread.sleep(2500);
    String screen = ask("{\"cmd\":\"screen\"}");
    record("menu.ambientNow", "screen " + str(screen, "state") + " with the pointer still over the face");
    events.clear();
    click(x + size / 2, y + (int) (size * 0.72));
    awaitEvent("\"state\":\"on\"", 10);
    Thread.sleep(1500);
    record("click.inAmbient", "woke the watch; taps fired: " + count("complicationTap") + " (a first touch in ambient only wakes)");

    // ---- close: the place and size are kept ------------------------------------------------------
    long q0 = System.nanoTime();
    ask("{\"cmd\":\"desktop\",\"close\":true}");
    proc.waitFor(60, TimeUnit.SECONDS);
    record("close", "exit " + proc.exitValue() + " after " + ms(q0) + " ms; kept at " + x + "," + y + ", " + size + " pt");
    Files.write(out.resolve("results.txt"), results, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    System.exit(0);
  }

  /** `--still`: two stills five seconds apart, each the awake face, and the cost between. */
  static void stills() throws Exception {
    Path png = out.resolve("still.png");
    long until = System.currentTimeMillis() + 30_000;
    while (!Files.exists(png) && System.currentTimeMillis() < until) Thread.sleep(100);
    long first = Files.getLastModifiedTime(png).toMillis();
    Files.copy(png, out.resolve("still-1.png"), StandardCopyOption.REPLACE_EXISTING);
    Thread.sleep(12_000);
    long second = Files.getLastModifiedTime(png).toMillis();
    Files.copy(png, out.resolve("still-2.png"), StandardCopyOption.REPLACE_EXISTING);
    String desk = ask("{\"cmd\":\"desktop\"}");
    var image = ImageIO.read(png.toFile());
    record("still", image.getWidth() + "x" + image.getHeight() + ", corner alpha " + (image.getRGB(0, 0) >>> 24)
        + ", written " + intOf(desk, "stillsWritten") + " times, last rewritten " + (second - first) + " ms after the first, in " + intOf(desk, "lastStillMs") + " ms");
    record("cpu.stills", cpu(30));
    finish();
  }

  static void finish() throws Exception {
    if (proc.isAlive()) {
      ask("{\"cmd\":\"desktop\",\"close\":true}");
      proc.waitFor(60, TimeUnit.SECONDS);
    }
    Files.write(out.resolve("results.txt"), results, StandardOpenOption.CREATE, StandardOpenOption.APPEND);
    System.exit(0);
  }

  /** CPU of the simulator JVM (the CLI's descendant running Robolectric) and of the CLI, in %. */
  static String cpu(int seconds) throws Exception {
    long sim = proc.descendants()
        .filter(p -> p.info().commandLine().map(c -> c.contains("robolectric")).orElse(false))
        .map(ProcessHandle::pid).reduce((a, b) -> b).orElse(-1L);
    long shell = proc.pid();
    // The start script execs java: the CLI is proc itself, or its java child.
    Optional<ProcessHandle> javaChild = proc.children().filter(p -> p.pid() != sim && p.info().command().map(c -> c.endsWith("java")).orElse(false)).findFirst();
    if (javaChild.isPresent()) shell = javaChild.get().pid();
    long s0 = ticks(sim), c0 = ticks(shell);
    Thread.sleep(seconds * 1000L);
    long s1 = ticks(sim), c1 = ticks(shell);
    return String.format("simulator %.1f%%, shell %.1f%% of one core over %d s", (s1 - s0) / (double) seconds, (c1 - c0) / (double) seconds, seconds);
  }

  static long ticks(long pid) throws IOException {
    String stat = Files.readString(Paths.get("/proc/" + pid + "/stat"));
    String[] f = stat.substring(stat.lastIndexOf(')') + 2).split(" ");
    return Long.parseLong(f[11]) + Long.parseLong(f[12]);
  }

  static void click(int x, int y) throws Exception {
    robot.mouseMove(x, y);
    Thread.sleep(80);
    robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
    Thread.sleep(40);
    robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
  }

  static void key(int code) throws Exception {
    robot.keyPress(code);
    robot.keyRelease(code);
    Thread.sleep(150);
  }

  /** A slot's `choice` and what it `shows`, from the `desktop` command's `complications`. */
  static String slotOf(String desk, int slot) {
    Matcher m = Pattern.compile("\\{\"id\":" + slot + ",\"where\":\"([^\"]*)\",\"choice\":\"([^\"]*)\",\"shows\":\"([^\"]*)\"").matcher(desk);
    return m.find() ? m.group(3) + " (" + m.group(1) + ", chosen: " + m.group(2) + ")" : "?";
  }

  static long count(String marker) {
    return events.stream().filter(e -> e.contains(marker)).count();
  }

  static void record(String name, String value) {
    String line = name + ": " + value;
    System.out.println(line);
    results.add(line);
  }

  static String ask(String json) throws Exception {
    int id;
    synchronized (DeskClockUsability.class) { id = nextId++; }
    in.write("{\"id\":" + id + "," + json.substring(1));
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

  /** The next event holding [marker], and the ones before it left in the queue's past. */
  static String awaitEvent(String marker, int seconds) throws Exception {
    long end = System.currentTimeMillis() + seconds * 1000L;
    List<String> seen = new ArrayList<>();
    try {
      while (System.currentTimeMillis() < end) {
        String e = events.poll(250, TimeUnit.MILLISECONDS);
        if (e != null) {
          seen.add(e);
          if (e.contains(marker)) return e;
        }
        if (!proc.isAlive()) throw new IllegalStateException("exited " + proc.exitValue());
      }
      throw new IllegalStateException("no " + marker);
    } finally {
      // Kept for count(): what arrived on the way.
      events.addAll(seen);
    }
  }

  static int intOf(String json, String key) {
    Matcher m = Pattern.compile("\"" + key + "\":(-?\\d+)").matcher(json);
    return m.find() ? Integer.parseInt(m.group(1)) : -1;
  }

  static String str(String json, String key) {
    Matcher m = Pattern.compile("\"" + key + "\":\"?([^\",}]*)").matcher(json);
    return m.find() ? m.group(1) : "?";
  }

  static long ms(long startNanos) { return (System.nanoTime() - startNanos) / 1_000_000; }

  static void shot(String name, int x, int y, int size) throws IOException {
    Rectangle screen = new Rectangle(Toolkit.getDefaultToolkit().getScreenSize());
    Rectangle r = new Rectangle(x - 20, y - 20, size + 40, size + 40).intersection(screen);
    ImageIO.write(robot.createScreenCapture(r), "png", out.resolve(name + ".png").toFile());
  }
}
