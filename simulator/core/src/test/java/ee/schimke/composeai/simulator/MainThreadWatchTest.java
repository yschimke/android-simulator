package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import org.json.JSONObject;
import org.junit.Test;

/** How a sample of the main thread's stack is judged. */
public class MainThreadWatchTest {

  private static final List<String> APP = MainThreadWatch.appPrefixes("com.example.notes");

  private static StackTraceElement frame(String cls, String method) {
    return new StackTraceElement(cls, method, cls + ".java", 1);
  }

  private static StackTraceElement[] stack(StackTraceElement... frames) {
    return frames;
  }

  @Test
  public void theAppsPackagesAreItsOwnAndItsOrganisations() {
    assertEquals(List.of("com.example.notes.", "com.example."), APP);
    assertEquals(List.of("org.app."), MainThreadWatch.appPrefixes("org.app"));
    // Never the framework's, whatever the app is called.
    assertEquals(
        List.of("com.google.android.apps.maps."),
        MainThreadWatch.appPrefixes("com.google.android.apps.maps"));
  }

  @Test
  public void anIdleLoopIsNotTheApps() {
    MainThreadWatch.Verdict verdict =
        MainThreadWatch.classify(
            stack(
                frame("jdk.internal.misc.Unsafe", "park"),
                frame("android.os.MessageQueue", "nativePollOnce"),
                frame("android.os.Looper", "loop")),
            Thread.State.WAITING,
            APP);
    assertEquals(MainThreadWatch.Kind.OTHER, verdict.kind);
    assertNull(verdict.appFrame);
  }

  @Test
  public void appCodeRunningIsTheApps() {
    MainThreadWatch.Verdict verdict =
        MainThreadWatch.classify(
            stack(
                frame("java.util.ArrayList", "sort"),
                frame("com.example.notes.NoteList", "sortAll"),
                frame("android.view.View", "performClick")),
            Thread.State.RUNNABLE,
            APP);
    assertEquals(MainThreadWatch.Kind.APP, verdict.kind);
    assertEquals("sortAll", verdict.appFrame.getMethodName());
  }

  @Test
  public void diskReadsSleepsAndLocksBlock() {
    MainThreadWatch.Verdict io =
        MainThreadWatch.classify(
            stack(
                frame("java.io.FileInputStream", "readBytes"),
                frame("java.io.FileInputStream", "read"),
                frame("com.example.data.Store", "load"),
                frame("android.app.Activity", "performCreate")),
            Thread.State.RUNNABLE,
            APP);
    assertEquals(MainThreadWatch.Kind.BLOCKING, io.kind);
    assertTrue(io.reason, io.reason.startsWith("I/O in java.io.FileInputStream"));
    assertEquals("com.example.data.Store", io.appFrame.getClassName());

    MainThreadWatch.Verdict sleep =
        MainThreadWatch.classify(
            stack(
                frame("java.lang.Thread", "sleep"), frame("com.example.notes.Splash", "onCreate")),
            Thread.State.TIMED_WAITING,
            APP);
    assertEquals(MainThreadWatch.Kind.BLOCKING, sleep.kind);

    MainThreadWatch.Verdict lock =
        MainThreadWatch.classify(
            stack(frame("com.example.notes.Cache", "get")), Thread.State.BLOCKED, APP);
    assertEquals("blocked on a lock", lock.reason);
  }

  @Test
  public void aSleepOnTheWatchedThreadIsAFinding() throws Exception {
    Protocol protocol = Protocol.create();
    List<JSONObject> found = new CopyOnWriteArrayList<>();
    protocol.addListener(
        line -> {
          if ("finding".equals(line.optString("event"))) found.add(line);
        });
    System.setProperty(Findings.PROPERTY, "anr");
    try {
      Findings.install(protocol::event);
    } finally {
      System.clearProperty(Findings.PROPERTY);
    }
    // This test's own package plays the app's: the sleep below is "app code" on its main thread.
    Thread main =
        new Thread(
            () -> {
              MainThreadWatch watch =
                  new MainThreadWatch(Thread.currentThread(), "ee.schimke.composeai.simulator");
              watch.start();
              sleepLikeAnApp(600);
              watch.stop();
            });
    main.start();
    main.join(10_000);
    assertEquals(1, found.size());
    JSONObject finding = found.get(0);
    assertEquals("anr.main-thread-blocking", finding.getString("id"));
    assertTrue(
        finding.getString("summary"), finding.getString("summary").contains("sleepLikeAnApp"));
    assertEquals("anr-audit-and-fix", finding.getJSONObject("skill").getString("id"));
  }

  private static void sleepLikeAnApp(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  @Test
  public void robolectricLoadingAClassIsNotTheAppsDoing() {
    MainThreadWatch.Verdict verdict =
        MainThreadWatch.classify(
            stack(
                frame(
                    "org.robolectric.internal.bytecode.SandboxClassLoader", "maybeInstrumentClass"),
                frame("java.lang.ClassLoader", "loadClass"),
                frame("com.example.notes.Editor", "<init>")),
            Thread.State.RUNNABLE,
            APP);
    assertEquals(MainThreadWatch.Kind.LOADING, verdict.kind);
  }

  private List<JSONObject> installFindings() {
    Protocol protocol = Protocol.create();
    List<JSONObject> found = new CopyOnWriteArrayList<>();
    protocol.addListener(
        line -> {
          if ("finding".equals(line.optString("event"))) found.add(line);
        });
    System.setProperty(Findings.PROPERTY, "anr");
    try {
      Findings.install(protocol::event);
    } finally {
      System.clearProperty(Findings.PROPERTY);
    }
    return found;
  }

  private static final StackTraceElement[] SAVING =
      stack(frame("com.example.notes.Editor", "save"), frame("android.os.Looper", "loop"));
  private static final StackTraceElement[] LOADING =
      stack(
          frame("org.robolectric.internal.bytecode.SandboxClassLoader", "maybeInstrumentClass"),
          frame("com.example.notes.Editor", "<init>"),
          frame("android.os.Looper", "loop"));
  private static final StackTraceElement[] IDLE =
      stack(frame("android.os.MessageQueue", "nativePollOnce"), frame("android.os.Looper", "loop"));

  @Test
  public void appCodeHoldingTheThreadForTwoSecondsIsAStallReportedOnce() throws Exception {
    List<JSONObject> found = installFindings();
    MainThreadWatch watch = new MainThreadWatch(Thread.currentThread(), "com.example.notes");
    long step = MainThreadWatch.SAMPLE_EVERY_MS;
    long t = 0;
    // A second of app code, a class loading (neither), then idle: the run starts again.
    for (; t < 1_000; t += step) watch.sample(SAVING, Thread.State.RUNNABLE, t);
    watch.sample(LOADING, Thread.State.RUNNABLE, t);
    watch.sample(IDLE, Thread.State.RUNNABLE, t += step);
    assertTrue(found.isEmpty());
    // Two seconds running, class loading in the middle: one stall, however long it goes on.
    long start = t += step;
    for (; t < start + 4_000; t += step) {
      watch.sample(t == start + 1_000 ? LOADING : SAVING, Thread.State.RUNNABLE, t);
    }
    assertEquals(1, found.size());
    JSONObject stall = found.get(0);
    assertEquals("anr.main-stall", stall.getString("id"));
    assertTrue(stall.getString("summary"), stall.getString("summary").contains("Editor.save"));
    assertEquals(2_000, stall.getJSONObject("evidence").getLong("ms"));
  }

  @Test
  public void secondsSpentLoadingClassesDoNotCountTowardAStall() throws Exception {
    List<JSONObject> found = installFindings();
    MainThreadWatch watch = new MainThreadWatch(Thread.currentThread(), "com.example.notes");
    // Half a second of app code, five seconds instrumenting a class, half a second more.
    long t = 0;
    for (; t < 500; t += 50) watch.sample(SAVING, Thread.State.RUNNABLE, t);
    for (; t < 5_500; t += 50) watch.sample(LOADING, Thread.State.RUNNABLE, t);
    for (; t < 6_000; t += 50) watch.sample(SAVING, Thread.State.RUNNABLE, t);
    assertTrue(found.toString(), found.isEmpty());
  }

  @Test
  public void aBlockingCallMustBeSeenTwiceRunning() throws Exception {
    List<JSONObject> found = installFindings();
    MainThreadWatch watch = new MainThreadWatch(Thread.currentThread(), "com.example.notes");
    StackTraceElement[] reading =
        stack(
            frame("java.io.FileInputStream", "readBytes"),
            frame("com.example.notes.Editor", "load"),
            frame("android.os.Looper", "loop"));
    watch.sample(reading, Thread.State.RUNNABLE, 0);
    watch.sample(IDLE, Thread.State.RUNNABLE, 50);
    watch.sample(reading, Thread.State.RUNNABLE, 100);
    assertTrue(found.isEmpty());
    watch.sample(reading, Thread.State.RUNNABLE, 150);
    assertEquals(1, found.size());
    assertEquals("anr.main-thread-blocking", found.get(0).getString("id"));
  }

  private static final StackTraceElement[] APP_SLEEPING =
      stack(
          frame("java.lang.Thread", "sleep"),
          frame("com.example.notes.NoteList", "onClick"),
          frame("android.view.View", "performClick"));

  private static final StackTraceElement[] IDLE_LOOP =
      stack(frame("android.os.MessageQueue", "nativePollOnce"), frame("android.os.Looper", "loop"));

  private static final StackTraceElement[] LOADING_CLASS =
      stack(
          frame("org.robolectric.internal.bytecode.SandboxClassLoader", "findClass"),
          frame("com.example.notes.NoteList", "onClick"));

  private static MainThreadWatch anrWatch(List<MainThreadWatch.Anr> anrs, long anrMs) {
    return new MainThreadWatch(Thread.currentThread(), "com.example.notes", anrMs, anrs::add);
  }

  @Test
  public void appCodeThatKeepsTheLoopFromTurningIsAnAnrReportedOnce() throws Exception {
    List<MainThreadWatch.Anr> anrs = new CopyOnWriteArrayList<>();
    MainThreadWatch watch = anrWatch(anrs, 5_000);
    for (long now = 0; now < 4_950; now += 50) {
      watch.anrSample(APP_SLEEPING, Thread.State.TIMED_WAITING, now, 7);
    }
    assertTrue("not yet: " + anrs, anrs.isEmpty());
    for (long now = 4_950; now < 9_000; now += 50) {
      watch.anrSample(APP_SLEEPING, Thread.State.TIMED_WAITING, now, 7);
    }
    assertEquals(1, anrs.size());
    MainThreadWatch.Anr anr = anrs.get(0);
    assertEquals(5_000, anr.ms);
    assertEquals("onClick", anr.appFrame.getMethodName());
    JSONObject event = anr.toJson("com.example.notes");
    assertEquals("anr", event.getString("kind"));
    assertEquals("main", event.getString("thread"));
    assertEquals("waiting in java.lang.Thread.sleep", event.getString("reason"));
    assertEquals(3, event.getJSONArray("stack").length());
    assertTrue(
        event.getString("message"),
        event.getString("message").startsWith("ANR in com.example.notes: the main thread has not"));
  }

  @Test
  public void aLoopThatTurnsIsNotAnAnrHoweverBusyTheAppIs() {
    List<MainThreadWatch.Anr> anrs = new CopyOnWriteArrayList<>();
    MainThreadWatch watch = anrWatch(anrs, 5_000);
    // App code in every sample for 20 s, but the loop turns once a second.
    for (long now = 0; now < 20_000; now += 50) {
      watch.anrSample(APP_SLEEPING, Thread.State.RUNNABLE, now, now / 1_000);
    }
    assertTrue(anrs.toString(), anrs.isEmpty());
  }

  @Test
  public void anIdleSampleEndsTheRunAndClassLoadingDoesNotCount() {
    List<MainThreadWatch.Anr> anrs = new CopyOnWriteArrayList<>();
    MainThreadWatch watch = anrWatch(anrs, 5_000);
    for (long now = 0; now < 4_000; now += 50) {
      watch.anrSample(APP_SLEEPING, Thread.State.TIMED_WAITING, now, 1);
    }
    watch.anrSample(IDLE_LOOP, Thread.State.WAITING, 4_000, 1);
    for (long now = 4_050; now < 8_000; now += 50) {
      watch.anrSample(APP_SLEEPING, Thread.State.TIMED_WAITING, now, 1);
    }
    assertTrue(anrs.toString(), anrs.isEmpty());
    // Ten seconds of Robolectric instrumenting a class the app loads: slow here, not on a device.
    for (long now = 8_000; now < 18_000; now += 50) {
      watch.anrSample(LOADING_CLASS, Thread.State.RUNNABLE, now, 1);
    }
    assertTrue(anrs.toString(), anrs.isEmpty());
  }

  @Test
  public void aThresholdOfZeroNeverReports() {
    List<MainThreadWatch.Anr> anrs = new CopyOnWriteArrayList<>();
    MainThreadWatch watch = anrWatch(anrs, 0);
    for (long now = 0; now < 60_000; now += 50) {
      watch.anrSample(APP_SLEEPING, Thread.State.TIMED_WAITING, now, 1);
    }
    assertTrue(anrs.isEmpty());
  }

  @Test
  public void theThresholdIsTheProperty() {
    String before = System.getProperty(MainThreadWatch.ANR_PROPERTY);
    try {
      System.clearProperty(MainThreadWatch.ANR_PROPERTY);
      assertEquals(MainThreadWatch.DEFAULT_ANR_MS, MainThreadWatch.anrMs());
      System.setProperty(MainThreadWatch.ANR_PROPERTY, "1500");
      assertEquals(1_500, MainThreadWatch.anrMs());
      System.setProperty(MainThreadWatch.ANR_PROPERTY, "0");
      assertEquals(0, MainThreadWatch.anrMs());
      System.setProperty(MainThreadWatch.ANR_PROPERTY, "soon");
      assertEquals(MainThreadWatch.DEFAULT_ANR_MS, MainThreadWatch.anrMs());
    } finally {
      if (before == null) System.clearProperty(MainThreadWatch.ANR_PROPERTY);
      else System.setProperty(MainThreadWatch.ANR_PROPERTY, before);
    }
  }
}
