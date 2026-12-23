package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNotSame;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.Instrumentation;
import android.content.Context;
import android.os.Bundle;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowInstrumentation;
import java.io.File;
import java.io.InputStream;
import java.nio.file.Files;
import java.util.Base64;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.jar.JarEntry;
import java.util.jar.JarOutputStream;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** {@link HelperInstrumentations}: an APK's instrumentation, run beside the app. */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 35, shadows = {SimulatorShadowInstrumentation.class})
public class HelperInstrumentationsTest {

  @Rule public final TemporaryFolder folder = new TemporaryFolder();

  private final Protocol protocol = Protocol.create();
  private final BlockingQueue<JSONObject> events = new LinkedBlockingQueue<>();
  private File classes;
  private File apk;

  /** A compiled {@code <manifest package="com.example.helper"><application /></manifest>}. */
  private static final String MANIFEST =
      "AwAIANQBAAABABwACAEAAAYAAAAAAAAAAAAAADQAAAAAAAAAAAAAABIAAABqAAAAfgAAAJAAAAC4"
          + "AAAABwBhAG4AZAByAG8AaQBkAAAAKgBoAHQAdABwADoALwAvAHMAYwBoAGUAbQBhAHMALgBhAG4A"
          + "ZAByAG8AaQBkAC4AYwBvAG0ALwBhAHAAawAvAHIAZQBzAC8AYQBuAGQAcgBvAGkAZAAAAAgAbQBh"
          + "AG4AaQBmAGUAcwB0AAAABwBwAGEAYwBrAGEAZwBlAAAAEgBjAG8AbQAuAGUAeABhAG0AcABsAGUA"
          + "LgBoAGUAbABwAGUAcgAAAAsAYQBwAHAAbABpAGMAYQB0AGkAbwBuAAAAAACAAQgACAAAAAABEAAY"
          + "AAAAAQAAAP////8AAAAAAQAAAAIBEAA4AAAAAQAAAP//////////AgAAABQAFAABAAAAAAAAAP//"
          + "//8DAAAABAAAAAgAAAMEAAAAAgEQACQAAAABAAAA//////////8FAAAAFAAUAAAAAAAAAAAAAwEQ"
          + "ABgAAAABAAAA//////////8FAAAAAwEQABgAAAABAAAA//////////8CAAAAAQEQABgAAAABAAAA"
          + "/////wAAAAABAAAA";

  /** Reports a status from its own thread, then does what its {@code then} argument says. */
  public static class Helper extends Instrumentation {
    private Bundle arguments;

    @Override
    public void onCreate(Bundle arguments) {
      this.arguments = arguments;
      start();
    }

    @Override
    public void onStart() {
      Bundle status = new Bundle();
      status.putString("package", getContext().getPackageName());
      status.putString("target", getTargetContext().getPackageName());
      status.putString("files", getContext().getFilesDir().getPath());
      status.putBoolean("ownClasses", getClass().getClassLoader() == getContext().getClassLoader());
      if ("store".equals(arguments.getString("then"))) store(status);
      sendStatus(3, status);
      switch (arguments.getString("then", "finish")) {
        case "crash":
          throw new IllegalStateException("helper broke");
        case "wait":
          try {
            Thread.sleep(60_000);
          } catch (InterruptedException e) {
            // Stopped.
          }
          break;
        default:
          Bundle result = new Bundle();
          result.putInt("answer", 42);
          finish(-1, result);
      }
    }

    /** Uses the names the app has its own data under. */
    private void store(Bundle status) {
      Context context = getContext();
      context.openOrCreateDatabase("shared.db", Context.MODE_PRIVATE, null).close();
      status.putString("databases", String.join(",", context.databaseList()));
      status.putBoolean("deleted", context.deleteDatabase("shared.db"));
      context.getSharedPreferences("shared", Context.MODE_PRIVATE).edit().putInt("n", 2).commit();
      context.deleteSharedPreferences("shared");
    }
  }

  @Before
  public void setUp() throws Exception {
    protocol.addListener(events::add);
    classes = folder.newFile("classes.jar");
    String name = Helper.class.getName().replace('.', '/') + ".class";
    try (JarOutputStream jar = new JarOutputStream(Files.newOutputStream(classes.toPath()));
        InputStream in = Helper.class.getClassLoader().getResourceAsStream(name)) {
      jar.putNextEntry(new JarEntry(name));
      in.transferTo(jar);
      jar.closeEntry();
    }
    apk = folder.newFile("base.apk");
    try (JarOutputStream zip = new JarOutputStream(Files.newOutputStream(apk.toPath()))) {
      zip.putNextEntry(new JarEntry("AndroidManifest.xml"));
      zip.write(Base64.getDecoder().decode(MANIFEST));
      zip.closeEntry();
    }
  }

  private Application app() {
    return RuntimeEnvironment.getApplication();
  }

  private JSONObject start(String run, String then) throws Exception {
    return HelperInstrumentations.command(
        new JSONObject()
            .put("op", "start")
            .put("run", run)
            .put("component", "com.example.helper/" + Helper.class.getName())
            .put("apk", apk.getPath())
            .put("classes", classes.getPath())
            .put("arguments", new JSONObject().put("then", then)),
        app(),
        protocol);
  }

  private JSONObject next(String run) throws Exception {
    JSONObject event = events.poll(20, TimeUnit.SECONDS);
    assertTrue("no event from " + run, event != null);
    assertEquals("instrumentation", event.getString("event"));
    assertEquals(run, event.getString("run"));
    return event;
  }

  private int running() throws Exception {
    return HelperInstrumentations.command(new JSONObject().put("op", "list"), app(), protocol)
        .getJSONArray("runs")
        .length();
  }

  @Test
  public void reportsItsStatusAndResult() throws Exception {
    start("r1", "finish");
    JSONObject status = next("r1");
    assertEquals("status", status.getString("kind"));
    assertEquals(3, status.getInt("code"));
    JSONObject results = status.getJSONObject("results");
    assertEquals("com.example.helper", results.getString("package"));
    assertEquals("true", results.getString("ownClasses"));
    // Its files are its own, not among the app's.
    String files = results.getString("files");
    assertTrue(files, files.contains("com.example.helper"));
    assertTrue(files, !files.startsWith(app().getDataDir().getPath() + File.separator));

    JSONObject finished = next("r1");
    assertEquals("finished", finished.getString("kind"));
    assertEquals(-1, finished.getInt("code"));
    assertEquals("42", finished.getJSONObject("results").getString("answer"));
    assertEquals(0, running());
  }

  @Test
  public void itsDatabasesAndPreferencesAreNotTheApps() throws Exception {
    app().openOrCreateDatabase("shared.db", Context.MODE_PRIVATE, null).close();
    app().getSharedPreferences("shared", Context.MODE_PRIVATE).edit().putInt("n", 1).commit();
    start("r5", "store");
    JSONObject results = next("r5").getJSONObject("results");
    assertTrue(results.toString(), results.getString("databases").contains("shared.db"));
    assertEquals("true", results.getString("deleted"));
    assertTrue("the app's database", app().getDatabasePath("shared.db").isFile());
    assertEquals(1, app().getSharedPreferences("shared", Context.MODE_PRIVATE).getInt("n", 0));
  }

  @Test
  public void aCrashEndsTheRunAndSaysWhy() throws Exception {
    start("r2", "crash");
    next("r2");
    JSONObject finished = next("r2");
    assertEquals("finished", finished.getString("kind"));
    assertEquals(0, finished.getInt("code"));
    assertEquals(
        "java.lang.IllegalStateException", finished.getJSONObject("results").getString("shortMsg"));
    assertEquals(0, running());
  }

  @Test
  public void stoppingThePackageEndsItsRuns() throws Exception {
    start("r3", "wait");
    next("r3");
    assertEquals(1, running());
    assertEquals(0, stop("com.example.other"));
    assertEquals(1, running());
    assertEquals(1, stop("com.example.helper"));
    assertEquals("finished", next("r3").getString("kind"));
    assertEquals(0, running());
  }

  /** As {@code start}, instrumenting the package {@code com.example.server}, itself as an APK. */
  private void startAgainst(String run, String then) throws Exception {
    JSONObject target =
        new JSONObject()
            .put("package", "com.example.server")
            .put("apk", apk.getPath())
            .put("classes", classes.getPath());
    HelperInstrumentations.command(
        new JSONObject()
            .put("op", "start")
            .put("run", run)
            .put("component", "com.example.helper/" + Helper.class.getName())
            .put("apk", apk.getPath())
            .put("classes", classes.getPath())
            .put("target", target)
            .put("arguments", new JSONObject().put("then", then)),
        app(),
        protocol);
  }

  @Test
  public void instrumentsAnotherPackageBesideTheApp() throws Exception {
    startAgainst("r5", "wait");
    JSONObject results = next("r5").getJSONObject("results");
    assertEquals("com.example.helper", results.getString("package"));
    assertEquals("com.example.server", results.getString("target"));
    // Its runner finds its own declaration, and what its libraries read of its package.
    assertEquals(
        "com.example.server",
        HelperInstrumentations.declaredFor("com.example.server").get(0).targetPackage);
    assertNotNull(HelperInstrumentations.application("com.example.server").metaData);
    assertNull(HelperInstrumentations.application(app().getPackageName()));

    // Stopping what it instruments ends it, as it runs in that package's process.
    assertEquals(1, stop("com.example.server"));
    assertEquals("finished", next("r5").getString("kind"));
  }

  @Test
  public void startingAgainEndsTheRunBefore() throws Exception {
    startAgainst("r6", "wait");
    next("r6");
    startAgainst("r7", "finish");
    assertEquals("finished", next("r6").getString("kind"));
    assertEquals("status", next("r7").getString("kind"));
  }

  @Test
  public void aReinstalledHelpersApplicationIsReadAgain() throws Exception {
    start("r9", "finish");
    File first = apk;
    apk = new File(folder.getRoot(), "again.apk");
    Files.copy(first.toPath(), apk.toPath());
    start("r10", "finish");
    assertEquals(
        apk.getPath(), HelperInstrumentations.application("com.example.helper").sourceDir);
  }

  @Test
  public void aRunnerCanListItsClasses() throws Exception {
    start("r8", "finish");
    assertEquals(
        java.util.List.of(Helper.class.getName()),
        HelperInstrumentations.classNames(apk.getPath()));
    assertTrue(HelperInstrumentations.classNames("/data/app/other/base.apk").isEmpty());
  }

  private int stop(String packageName) throws Exception {
    return HelperInstrumentations.command(
            new JSONObject().put("op", "stop").put("package", packageName), app(), protocol)
        .getInt("stopped");
  }

  @Test
  public void refusesAClassThatIsNotThere() {
    IllegalArgumentException refused =
        assertThrows(
            IllegalArgumentException.class,
            () ->
                HelperInstrumentations.command(
                    new JSONObject()
                        .put("op", "start")
                        .put("run", "r4")
                        .put("component", "com.example.helper/.Missing")
                        .put("apk", apk.getPath())
                        .put("classes", classes.getPath()),
                    app(),
                    protocol));
    assertTrue(refused.getMessage(), refused.getMessage().contains("com.example.helper/.Missing"));
  }

  @Test
  public void aHelpersClassesAreItsOwnAndThePlatformsAreShared() throws Exception {
    try (HelperInstrumentations.HelperClassLoader loader =
        new HelperInstrumentations.HelperClassLoader(
            java.util.List.of(classes), getClass().getClassLoader())) {
      Class<?> own = loader.loadClass(Helper.class.getName());
      assertNotSame(Helper.class, own);
      assertSame(loader, own.getClassLoader());
      assertSame(Instrumentation.class, own.getSuperclass());
      assertSame(HelperInstrumentations.class, loader.loadClass(HelperInstrumentations.class.getName()));
    }
  }
}
