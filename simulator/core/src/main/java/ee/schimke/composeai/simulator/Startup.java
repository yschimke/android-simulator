package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.stdio.ProcessStreams;
import java.lang.management.ManagementFactory;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Where a launch spends its time, reported as the {@code ready} event's {@code startup}: the JVM
 * starting, Robolectric's sandbox being built, the application and its providers being created,
 * and the first activity reaching its first frame.
 *
 * <p>The marks are system properties (epoch milliseconds), not fields: this class is loaded both
 * by {@link LaunchMain}'s class loader and by the sandbox's, and both must see one set. The CLI
 * adds {@value #CLI_PROPERTY}, the moment it started the JVM, so the JVM's own start-up counts.
 *
 * <p>Each mark is also reported as it happens, as a {@code startup} event naming its phase, so a
 * launch's progress can be shown while it starts rather than only summed up once it is ready.
 */
final class Startup {

  static final String PREFIX = "composeai.simulator.t.";
  /** When the CLI started this JVM, set on its command line. */
  static final String CLI_PROPERTY = PREFIX + "launched";

  static final String MAIN = "main";
  static final String SANDBOX = "sandbox";
  static final String PROVIDERS = "providers";
  static final String APPLICATION = "application";
  static final String READY = "ready";
  /** When a standby simulator was told to go: its launch, as far as the CLI is concerned. */
  static final String GO = "go";

  /** How many files of a predecessor's data {@link AppFiles#restore} put back. */
  static final String RESTORED_PROPERTY = "composeai.simulator.restoredFiles";

  /** Why restoring a predecessor's data failed, when it did. */
  static final String RESTORE_ERROR_PROPERTY = "composeai.simulator.restoreError";

  /** The backup agent whose {@code onRestoreFinished} a restore from a backup set called. */
  static final String RESTORE_AGENT_PROPERTY = "composeai.simulator.restoreAgent";

  static void mark(String name) {
    long now = System.currentTimeMillis();
    System.setProperty(PREFIX + name, Long.toString(now));
    // As it happens, for whoever shows a launch's progress: the ready event reports its own.
    if (!READY.equals(name)) progress(name, now);
  }

  /**
   * A {@code startup} event, {@code {"event":"startup","phase":"sandbox","atMs":...}}, on the
   * control channel. Built without {@code org.json}: {@link LaunchMain} marks outside the sandbox,
   * where it is {@code android.jar}'s stub. No-op when the control channel is off.
   */
  static void progress(String phase, long atMillis) {
    if (!"stdio".equals(System.getProperty(Protocol.CONTROL_PROPERTY))) return;
    ProcessStreams.OUT.println(progressLine(phase, atMillis));
  }

  static String progressLine(String phase, long atMillis) {
    return "{\"event\":\"startup\",\"phase\":"
        + Protocol.quote(phase)
        + ",\"atMs\":"
        + atMillis
        + "}";
  }

  /**
   * Milliseconds per phase: {@code jvm} (process start to {@code main}), {@code sandbox}, {@code
   * application} (from the sandbox to {@code Application.onCreate()} returning, providers
   * included), {@code firstActivity} (to its first frame), and {@code totalMs} from the CLI's
   * start of this JVM, or the JVM's own start when the CLI did not say.
   */
  static JSONObject describe() {
    long jvm = ManagementFactory.getRuntimeMXBean().getStartTime();
    long launched = time(CLI_PROPERTY, jvm);
    long main = time(MAIN, jvm);
    long sandbox = time(SANDBOX, main);
    long application = time(APPLICATION, sandbox);
    long ready = time(READY, application);
    String go = System.getProperty(PREFIX + GO);
    String bound = System.getProperty(PREFIX + PooledBind.BOUND);
    JSONObject out = new JSONObject();
    try {
      if (bound != null) {
        // A pooled JVM: the JVM, the sandbox and the framework's classes before any app was named.
        long boundAt = Long.parseLong(bound);
        long asked = time(PREFIX + "asked", boundAt);
        out.put("pooled", true);
        out.put("preparedMs", Math.max(0, time(PooledBind.POOLED, boundAt) - launched));
        out.put("bindWaitMs", Math.max(0, boundAt - asked));
        out.put("applicationMs", Math.max(0, application - boundAt));
        out.put("firstActivityMs", Math.max(0, ready - application));
        out.put("totalMs", Math.max(0, ready - asked));
      } else if (go != null) {
        // A standby: everything up to the go was paid before anyone asked.
        long goAt = Long.parseLong(go);
        long asked = time(PREFIX + "asked", goAt);
        out.put("standby", true);
        out.put("preparedMs", Math.max(0, time("standby", goAt) - launched));
        out.put("applicationMs", Math.max(0, application - goAt));
        out.put("firstActivityMs", Math.max(0, ready - application));
        out.put("totalMs", Math.max(0, ready - asked));
      } else {
        out.put("jvmMs", Math.max(0, main - launched));
        out.put("sandboxMs", Math.max(0, sandbox - main));
        out.put("applicationMs", Math.max(0, application - sandbox));
        out.put("firstActivityMs", Math.max(0, ready - application));
        out.put("totalMs", Math.max(0, ready - launched));
      }
      String restored = System.getProperty(RESTORED_PROPERTY);
      if (restored != null) out.put("restoredFiles", Integer.parseInt(restored));
      String restoreError = System.getProperty(RESTORE_ERROR_PROPERTY);
      if (restoreError != null) out.put("restoreError", restoreError);
      String agent = System.getProperty(RESTORE_AGENT_PROPERTY);
      if (agent != null) out.put("restoreAgent", agent);
      String dexJson = dexStatsJson();
      if (dexJson != null) {
        out.put("dexTranslator", "apksim");
        out.put("dex", new JSONObject(dexJson));
      } else {
        String configured = System.getProperty("composeai.simulator.dexTranslator");
        out.put("dexTranslator", configured != null && !configured.isBlank() ? configured : "dex2jar");
      }
      if (Boolean.getBoolean("composeai.simulator.singleShadowMap")
          || "true".equalsIgnoreCase(System.getenv("ANDROID_SIMULATOR_SINGLE_SHADOW_MAP"))) {
        out.put("singleShadowMap", true);
      }
      boolean aotActive =
          ManagementFactory.getRuntimeMXBean().getInputArguments().stream()
              .anyMatch(arg -> arg.startsWith("-XX:AOTCache="));
      if (aotActive) out.put("aotCache", true);
      String flatJar = System.getProperty("composeai.simulator.flatFrameworkJar");
      if (flatJar != null && !flatJar.isBlank()) out.put("flatFramework", true);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  private static String dexStatsJson() {
    try {
      ClassLoader cl = Startup.class.getClassLoader();
      if (cl == null) return null;
      Object res = cl.getClass().getMethod("dexStatsJson").invoke(cl);
      return res instanceof String s ? s : null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static long time(String name, long fallback) {
    String value = System.getProperty(name.startsWith(PREFIX) ? name : PREFIX + name);
    if (value == null) return fallback;
    try {
      return Long.parseLong(value);
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  private Startup() {}
}
