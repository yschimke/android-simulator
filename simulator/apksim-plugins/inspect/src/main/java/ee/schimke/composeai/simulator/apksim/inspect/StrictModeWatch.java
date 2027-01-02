package ee.schimke.composeai.simulator.apksim.inspect;

import android.os.StrictMode;
import android.os.strictmode.Violation;
import java.lang.reflect.Field;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The framework's own StrictMode on the app's main thread and process, without a line in the app: from before its
 * providers and Application.onCreate with the system property that the plugin reads, or from now on with `strictmode on`. Violations go to the
 * app's log as on a device, and the `strictmode` command lists them, one entry for each kind and place in the app, with its count.
 *
 * <p>What apksim or Robolectric does itself is left out of the list ({@link #violated}). An app that sets its own policy
 * replaces this one, as on a device (`replaced` in the answer).
 */
final class StrictModeWatch {
  static final String USAGE = "error: usage: strictmode [on | off | clear]";

  /** The most kinds of violation kept, and the stack frames of each. */
  private static final int MAX_KEPT = 200, MAX_FRAMES = 20;

  private static final Map<String, Kept> KEPT = new LinkedHashMap<>();
  /** The policies the process had before ours, for `strictmode off`; null while off. */
  private static StrictMode.ThreadPolicy threadBefore;
  private static StrictMode.VmPolicy vmBefore;

  private StrictModeWatch() {}

  private static final class Kept {
    final String type, message, thread;
    final List<String> stack;
    int count;

    Kept(String type, String message, String thread, List<String> stack) {
      this.type = type;
      this.message = message;
      this.thread = thread;
      this.stack = stack;
    }
  }

  private static final StrictMode.OnThreadViolationListener THREAD = StrictModeWatch::violated;
  private static final StrictMode.OnVmViolationListener VM = StrictModeWatch::violated;

  /** On the main thread, again after the app replaced a policy. What the policies already punish stays punished. */
  static void on() {
    StrictMode.ThreadPolicy thread = StrictMode.getThreadPolicy();
    if (!ours(thread)) {
      threadBefore = thread;
      StrictMode.setThreadPolicy(new StrictMode.ThreadPolicy.Builder(thread).detectAll().penaltyLog().penaltyListener(Runnable::run, THREAD).build());
    }
    StrictMode.VmPolicy vm = StrictMode.getVmPolicy();
    if (!ours(vm)) {
      vmBefore = vm;
      // Not detectAll: cleartext traffic needs a device's netd, and activity instances are counted by its ActivityThread.
      StrictMode.setVmPolicy(new StrictMode.VmPolicy.Builder(vm).detectLeakedSqlLiteObjects().detectLeakedClosableObjects()
          .detectLeakedRegistrationObjects().detectFileUriExposure().detectContentUriWithoutPermission()
          .detectIncorrectContextUse().detectUnsafeIntentLaunch().penaltyLog().penaltyListener(Runnable::run, VM).build());
    }
  }

  /** The policies from before, but not over one that the app set since. */
  private static void off() {
    if (threadBefore != null && ours(StrictMode.getThreadPolicy())) StrictMode.setThreadPolicy(threadBefore);
    if (vmBefore != null && ours(StrictMode.getVmPolicy())) StrictMode.setVmPolicy(vmBefore);
    threadBefore = null;
    vmBefore = null;
  }

  /** By the listener: a policy the app relaxed for a while (allowThreadDiskReads) and set back is another object. */
  private static boolean ours(Object policy) {
    try {
      Field field = policy.getClass().getDeclaredField("mListener");
      field.setAccessible(true);
      Object listener = field.get(policy);
      return listener == THREAD || listener == VM;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException("StrictMode's policies are not as expected", e);
    }
  }

  /** `strictmode [on | off | clear]`, on the main thread: a thread's policy is its own. */
  static String command(String[] a) throws JSONException {
    if (a.length > 2) return USAGE;
    switch (a.length < 2 ? "" : a[1]) {
      case "" -> {}
      case "on" -> on();
      case "off" -> off();
      case "clear" -> {
        synchronized (KEPT) {
          KEPT.clear();
        }
      }
      default -> {
        return USAGE;
      }
    }
    JSONArray violations = new JSONArray();
    int total = 0;
    synchronized (KEPT) {
      for (Kept k : KEPT.values()) {
        total += k.count;
        violations.put(new JSONObject().put("type", k.type).put("message", k.message == null ? JSONObject.NULL : k.message)
            .put("thread", k.thread).put("count", k.count).put("stack", new JSONArray(k.stack)));
      }
    }
    JSONObject o = new JSONObject().put("on", threadBefore != null);
    if (threadBefore != null) {
      JSONArray replaced = new JSONArray();
      if (!ours(StrictMode.getThreadPolicy())) replaced.put("thread");
      if (!ours(StrictMode.getVmPolicy())) replaced.put("vm");
      if (replaced.length() > 0) o.put("replaced", replaced);  // by the app: nothing more is found of these until `strictmode on`
    }
    return o.put("total", total).put("violations", violations).toString();
  }

  /**
   * Kept when the app's code made the call: its frame is the nearest one that is neither the platform's nor a shadow's
   * (Robolectric's stand-in for a framework method, on the way down). The stack ends where what runs the app begins.
   */
  private static void violated(Violation v) {
    // What was never closed is found by the finalizer; the cause says where it was opened.
    if (!kept(v, v.getStackTrace(), false) && v.getCause() != null) kept(v, v.getCause().getStackTrace(), true);
  }

  private static boolean kept(Violation v, StackTraceElement[] trace, boolean opened) {
    AppStack at = AppStack.of(trace, StrictModeWatch::reports);
    if (at == null) return false;
    // One entry a place in the app: opening a database reads the disk ten times over. What was left open is told apart whole.
    String type = v.getClass().getSimpleName();
    String key = type + "\n" + (opened ? String.join("\n", at.stack) : at.place());
    List<String> stack = at.first(MAX_FRAMES);
    synchronized (KEPT) {
      Kept k = KEPT.get(key);
      if (k == null) {
        if (KEPT.size() >= MAX_KEPT) return true;
        String message = v.getMessage();
        KEPT.put(key, k = new Kept(type, message == null || message.isEmpty() ? null : message, Thread.currentThread().getName(), stack));
      }
      k.count++;
    }
    return true;
  }

  /** StrictMode's and BlockGuard's own frames, on top of the call that violated. */
  private static boolean reports(String c) {
    return c.startsWith("android.os.StrictMode") || c.startsWith("android.os.strictmode.") || c.startsWith("dalvik.system.BlockGuard")
        || c.startsWith("dalvik.system.CloseGuard") || c.equals("libcore.io.BlockGuardOs") || c.equals("java.lang.Throwable")
        || c.equals(StrictModeWatch.class.getName());
  }
}
