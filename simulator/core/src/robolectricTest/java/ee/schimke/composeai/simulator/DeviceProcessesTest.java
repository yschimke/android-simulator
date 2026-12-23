package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.hardware.display.DisplayManager;
import android.media.MediaCodec;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowMediaCodec;
import java.io.BufferedReader;
import java.io.File;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.lang.reflect.Field;
import java.lang.reflect.Proxy;
import java.net.ServerSocket;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Base64;
import java.util.List;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.util.ReflectionHelpers;

/** {@link DeviceProcesses}: a program's {@code main}, run as a process of the device's. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = SimulatorShadowMediaCodec.class)
public class DeviceProcessesTest {

  @Rule public final TemporaryFolder folder = new TemporaryFolder();

  private final Protocol protocol = Protocol.create();
  private final BlockingQueue<JSONObject> events = new LinkedBlockingQueue<>();
  private File classes;

  /** Does what its first argument says, as a device tool's server might. */
  public static class Program {
    public static void main(String[] args) throws Exception {
      switch (args[0]) {
        case "print":
          System.out.println("out " + args[1]);
          System.err.println("err " + System.getProperty("who") + " " + System.getenv("CLASSPATH"));
          return;
        case "exit":
          Runtime.getRuntime().addShutdownHook(new Thread(() -> System.out.println("hook")));
          try {
            System.exit(7);
          } finally {
            System.out.println("not reached");
          }
        case "exitElsewhere":
          new Thread(() -> System.exit(3)).start();
          while (true) {
            try {
              Thread.sleep(10);
            } catch (InterruptedException e) {
              // A server that ignores it.
            }
          }
        case "crash":
          throw new IllegalStateException("program broke");
        case "serve":
          try (ServerSocket server = new ServerSocket(0)) {
            System.out.println(server.getLocalPort());
            server.accept();
          }
          return;
        case "worker":
          // One thread that starts another, once main is done.
          new Thread(
                  () -> {
                    pause();
                    new Thread(
                            () -> {
                              pause();
                              System.out.println("worked");
                            })
                        .start();
                  })
              .start();
          return;
        case "bind":
          ServerSocket bound = args.length > 1 ? new ServerSocket() : new ServerSocket(0);
          if (!bound.isBound()) bound.bind(null);
          System.out.println(bound.getLocalPort());
          while (true) Thread.sleep(1000);
        case "looper":
          System.out.println(Looper.getMainLooper());
          Looper.prepareMainLooper();
          System.out.println(Looper.getMainLooper() == Looper.myLooper());
          return;
        case "looperField":
          Looper.prepare();
          Field main = Looper.class.getDeclaredField("sMainLooper");
          main.setAccessible(true);
          main.set(null, Looper.myLooper());
          System.out.println(Looper.getMainLooper() == Looper.myLooper());
          return;
        case "listen":
          HandlerThread thread = new HandlerThread("listen");
          thread.start();
          // As a server does: a proxy in the system's class loader, which has Android's classes.
          Object listener =
              Proxy.newProxyInstance(
                  ClassLoader.getSystemClassLoader(),
                  new Class<?>[] {DisplayManager.DisplayListener.class},
                  (proxy, method, arguments) ->
                      switch (method.getName()) {
                        case "equals" -> proxy == arguments[0];
                        case "hashCode" -> 1;
                        default -> null;
                      });
          RuntimeEnvironment.getApplication()
              .getSystemService(DisplayManager.class)
              .registerDisplayListener(
                  (DisplayManager.DisplayListener) listener, new Handler(thread.getLooper()));
          System.out.println("listening");
          return;
        case "encoders":
          System.out.println(MediaCodec.createEncoderByType("video/avc").getName());
          try {
            MediaCodec.createEncoderByType("video/hevc");
          } catch (IllegalArgumentException e) {
            System.out.println(e.getMessage());
          }
          return;
        case "activityThread":
          Class<?> type = Class.forName("android.app.ActivityThread");
          Field current = type.getDeclaredField("sCurrentActivityThread");
          current.setAccessible(true);
          Object before = current.get(null);
          current.set(null, type.getMethod("systemMain").invoke(null));
          System.out.println(current.get(null) == before);
          System.out.println(
              type.getMethod("systemMain").invoke(null)
                  == type.getMethod("currentActivityThread").invoke(null));
          return;
        case "file":
          File file = new File("/data/local/tmp/dir", "a.txt");
          file.getParentFile().mkdirs();
          try (java.io.FileOutputStream out = new java.io.FileOutputStream(file)) {
            out.write("written".getBytes(StandardCharsets.UTF_8));
          }
          return;
        case "cat":
          BufferedReader in = new BufferedReader(new InputStreamReader(System.in));
          for (String line; (line = in.readLine()) != null; ) System.out.println("read " + line);
          return;
        case "child":
          Process child = Runtime.getRuntime().exec(new String[] {"getprop", "a b"});
          String said = new String(child.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
          System.out.println(child.waitFor() + " " + said);
          return;
        case "childKilled":
          String[] environment = {"a=b"};
          Runtime runtime = Runtime.getRuntime();
          report(runtime.exec("serve it", environment, null));
          report(runtime.exec(new String[] {"serve", "it"}, environment, new File("/")));
          return;
        default:
          throw new IllegalArgumentException(args[0]);
      }
    }

    private static void report(Process child) throws Exception {
      BufferedReader out = new BufferedReader(new InputStreamReader(child.getInputStream()));
      String line = out.readLine();
      child.destroy();
      System.out.println(child.waitFor() + " " + line);
    }

    private static void pause() {
      try {
        Thread.sleep(300);
      } catch (InterruptedException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  @Before
  public void setUp() throws Exception {
    protocol.addListener(events::add);
    classes = folder.newFile("classes.jar");
    String name = Program.class.getName().replace('.', '/') + ".class";
    try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(classes.toPath()));
        InputStream in = Program.class.getClassLoader().getResourceAsStream(name)) {
      jar.putNextEntry(new JarEntry(name));
      in.transferTo(jar);
      jar.closeEntry();
    }
  }

  private void start(String run, String... arguments) throws Exception {
    startClass(run, Program.class.getName(), arguments);
  }

  private void startClass(String run, String type, String... arguments) throws Exception {
    DeviceProcesses.command(
        new JSONObject()
            .put("op", "start")
            .put("run", run)
            .put("class", type)
            .put("classes", new JSONArray().put(classes.getPath()))
            .put("arguments", new JSONArray(arguments))
            .put("properties", new JSONObject().put("who", "me"))
            .put("environment", new JSONObject().put("CLASSPATH", "/data/local/tmp/a.jar"))
            .put("files", new JSONObject().put("/data/local/tmp", folder.getRoot().getPath())),
        protocol);
  }

  private JSONObject command(String op, String run, Object... more) throws Exception {
    JSONObject command = new JSONObject().put("op", op).put("run", run);
    for (int i = 0; i < more.length; i += 2) command.put((String) more[i], more[i + 1]);
    return DeviceProcesses.command(command, protocol);
  }

  private JSONObject next(String kind) throws Exception {
    JSONObject event = events.poll(10, TimeUnit.SECONDS);
    assertNotNull("no event", event);
    assertEquals(event.toString(), kind, event.getString("kind"));
    return event;
  }

  private String text(String kind) throws Exception {
    return new String(
        Base64.getDecoder().decode(next(kind).getString("data")), StandardCharsets.UTF_8);
  }

  private int exit() throws Exception {
    return next("exit").getInt("code");
  }

  @Test
  public void itsOutputAndExitAreEvents() throws Exception {
    start("1", "print", "hello");
    assertEquals("out hello\n", text("stdout"));
    assertEquals("err me /data/local/tmp/a.jar\n", text("stderr"));
    assertEquals(0, exit());
    assertEquals(0, command("list", "1").getJSONArray("runs").length());
  }

  @Test
  public void systemExitEndsTheProcessAlone() throws Exception {
    start("1", "exit");
    assertEquals("hook\n", text("stdout"));
    assertEquals(7, exit());
    start("2", "exitElsewhere");
    assertEquals(3, exit());
    assertTrue(events.isEmpty());
  }

  @Test
  public void itRunsUntilItsLastWorkerEnds() throws Exception {
    start("a", "worker");
    assertEquals("worked\n", text("stdout"));
    assertEquals(0, exit());
  }

  @Test
  public void aCrashIsPrintedAndEndsIt() throws Exception {
    start("1", "crash");
    assertTrue(text("stderr").startsWith("java.lang.IllegalStateException: program broke"));
    JSONObject event = events.poll(10, TimeUnit.SECONDS);
    while (event != null && event.getString("kind").equals("stderr")) {
      event = events.poll(10, TimeUnit.SECONDS);
    }
    assertEquals(1, event.getInt("code"));
  }

  @Test
  public void aMissingClassIsSaid() throws Exception {
    startClass("1", "com.example.None");
    assertTrue(text("stderr").startsWith("ERROR: could not find class 'com.example.None'"));
    assertEquals(134, exit());
  }

  @Test
  public void stoppingItFreesItsPort() throws Exception {
    stoppingFreesThePort("serve");
  }

  @Test
  public void stoppingItFreesAPortItNeverAcceptedOn() throws Exception {
    stoppingFreesThePort("bind");
    stoppingFreesThePort("bind", "later");
  }

  private void stoppingFreesThePort(String... arguments) throws Exception {
    start("1", arguments);
    int port = Integer.parseInt(text("stdout").trim());
    // Taken over by the process in accept().
    long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
    Thread.sleep(100);
    assertEquals(1, command("list", "1").getJSONArray("runs").length());
    assertTrue(command("stop", "1", "code", 143).getBoolean("stopped"));
    assertEquals(143, exit());
    assertFalse(command("stop", "1").getBoolean("stopped"));
    while (true) {
      try (ServerSocket again = new ServerSocket(port)) {
        break;
      } catch (java.net.BindException e) {
        assertTrue("still bound", System.nanoTime() < deadline);
        Thread.sleep(20);
      }
    }
  }

  @Test
  public void itsMainLooperIsItsOwn() throws Exception {
    Looper app = Looper.getMainLooper();
    start("1", "looper");
    assertEquals("null\n", text("stdout"));
    assertEquals("true\n", text("stdout"));
    assertEquals(0, exit());
    assertSame(app, Looper.getMainLooper());
  }

  @Test
  public void theMainLooperItSetsIsItsOwn() throws Exception {
    Looper app = Looper.getMainLooper();
    start("1", "looperField");
    assertEquals("true\n", text("stdout"));
    assertEquals(0, exit());
    assertSame(app, Looper.getMainLooper());
  }

  @Test
  public void itsDisplayListenersEndWithIt() throws Exception {
    Object displays =
        ReflectionHelpers.callStaticMethod(
            Class.forName("android.hardware.display.DisplayManagerGlobal"), "getInstance");
    List<?> listeners = ReflectionHelpers.getField(displays, "mDisplayListeners");
    int before = listeners.size();
    start("1", "listen");
    assertEquals("listening\n", text("stdout"));
    assertTrue(command("stop", "1", "code", 143).getBoolean("stopped"));
    assertEquals(143, exit());
    assertEquals(before, listeners.size());
  }

  @Test
  public void itHasNoVideoEncoderThatOnlyPretends() throws Exception {
    start("1", "encoders");
    assertEquals("c2.simulator.avc.encoder\n", text("stdout"));
    assertEquals(
        "Failed to initialize video/hevc, error 0xfffffffe (NAME_NOT_FOUND)\n", text("stdout"));
    assertEquals(0, exit());
  }

  @Test
  public void theAppsActivityThreadStays() throws Exception {
    Object before = RuntimeEnvironment.getActivityThread();
    start("1", "activityThread");
    assertEquals("true\n", text("stdout"));
    assertEquals("true\n", text("stdout"));
    assertEquals(0, exit());
    assertSame(before, RuntimeEnvironment.getActivityThread());
  }

  @Test
  public void aDevicePathIsTheDevicesFile() throws Exception {
    start("1", "file");
    assertEquals(0, exit());
    File written = new File(folder.getRoot(), "dir/a.txt");
    assertEquals("written", Files.readString(written.toPath()));
  }

  @Test
  public void itReadsItsInput() throws Exception {
    start("1", "cat");
    String data = Base64.getEncoder().encodeToString("one\ntwo".getBytes(StandardCharsets.UTF_8));
    command("input", "1", "data", data);
    assertEquals("read one\n", text("stdout"));
    command("input", "1", "end", true);
    assertEquals("read two\n", text("stdout"));
    assertEquals(0, exit());
  }

  @Test
  public void aChildIsRunByTheDevicesShell() throws Exception {
    start("1", "child");
    JSONObject child = next("child");
    assertEquals("[\"getprop\",\"a b\"]", child.getJSONArray("command").toString());
    String said = Base64.getEncoder().encodeToString("answer".getBytes(StandardCharsets.UTF_8));
    command("child", "1", "child", child.getString("child"), "stdout", said);
    command("child", "1", "child", child.getString("child"), "code", 5);
    assertEquals("5 answer\n", text("stdout"));
    assertEquals(0, exit());
  }

  @Test
  public void aChildsOutputIsReadWhileItRuns() throws Exception {
    start("1", "childKilled");
    for (int i = 0; i < 2; i++) {
      JSONObject child = next("child");
      assertEquals("[\"serve\",\"it\"]", child.getJSONArray("command").toString());
      assertEquals("b", child.getJSONObject("environment").getString("a"));
      String said = Base64.getEncoder().encodeToString("ready\n".getBytes(StandardCharsets.UTF_8));
      command("child", "1", "child", child.getString("child"), "stdout", said);
      assertTrue(next("childInput").getBoolean("kill"));
      assertEquals("143 ready\n", text("stdout"));
    }
    assertEquals(0, exit());
  }
}
