package ee.schimke.composeai.simulator;

import android.os.Build;
import android.os.StrictMode;
import android.os.strictmode.Violation;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * {@code --strict-mode}: the app's main thread and VM run under {@link StrictMode}, as a debug build
 * that turns it on in {@code Application.onCreate()} does, without the APK doing so. Violations go
 * to logcat as StrictMode's own {@code penaltyLog} writes them (tag {@code StrictMode}), and are
 * kept, grouped by kind and stack, for the {@code strictMode} command and its {@code strictMode}
 * events.
 *
 * <p>The main thread detects everything ({@code detectAll}); the VM what a JVM can see the app do
 * (leaked closeables, SQLite objects and registrations, file URIs, content URIs without
 * permission, incorrect context use, unsafe intent launches). Activity leaks are the leak
 * detector's ({@code leaks}); cleartext traffic the app's network security config refuses, as on a
 * device ({@code detectCleartextNetwork} would need netd, which the simulator has none of). An app
 * that sets its own policy replaces this one, as on a device. The simulator's own work runs under
 * none ({@link SystemWork}), and a violation whose nearest caller outside the platform is the
 * simulator's is left out.
 */
public final class StrictModeWatch {

  public static final String PROPERTY = "composeai.simulator.strictMode";

  /** The most distinct violations kept. */
  static final int MAX_KEPT = 200;

  /** The stack frames kept and reported per violation. */
  static final int MAX_FRAMES = 20;

  private static final Map<String, Kept> kept = new LinkedHashMap<>();
  private static final List<Consumer<JSONObject>> listeners = new CopyOnWriteArrayList<>();
  private static volatile boolean enabled;

  private StrictModeWatch() {}

  private static final class Kept {
    final String type;
    final String message;
    final String thread;
    final List<String> stack;
    int count;

    Kept(String type, String message, String thread, List<String> stack) {
      this.type = type;
      this.message = message;
      this.thread = thread;
      this.stack = stack;
    }

    JSONObject json() {
      return new Protocol.Json()
          .put("type", type)
          .put("message", message)
          .put("thread", thread)
          .put("count", count)
          .put("stack", new JSONArray(stack))
          .object();
    }
  }

  /** {@code --strict-mode}: on the main thread, before the app's providers and {@code onCreate}. */
  public static void install() {
    if (Boolean.getBoolean(PROPERTY)) enable();
  }

  /**
   * The policies, on the calling thread (the main thread's, from launch or the {@code strictMode}
   * command's {@code enable}) and the VM.
   */
  static void enable() {
    enabled = true;
    StrictMode.ThreadPolicy.Builder thread =
        new StrictMode.ThreadPolicy.Builder().detectAll().penaltyLog();
    StrictMode.VmPolicy.Builder vm =
        new StrictMode.VmPolicy.Builder()
            .detectLeakedSqlLiteObjects()
            .detectLeakedClosableObjects()
            .detectLeakedRegistrationObjects()
            .detectFileUriExposure()
            .penaltyLog();
    int sdk = Build.VERSION.SDK_INT;
    if (sdk >= 26) vm.detectContentUriWithoutPermission();
    if (sdk >= 31) vm.detectIncorrectContextUse().detectUnsafeIntentLaunch();
    if (sdk >= 28) {
      thread.penaltyListener(Runnable::run, StrictModeWatch::violated);
      vm.penaltyListener(Runnable::run, StrictModeWatch::violated);
    }
    StrictMode.setThreadPolicy(thread.build());
    StrictMode.setVmPolicy(vm.build());
  }

  /** Called with each violation not seen before, on the thread that violated. */
  public static void addListener(Consumer<JSONObject> listener) {
    listeners.add(listener);
  }

  private static void violated(Violation v) {
    String message = v.getMessage();
    record(
        v.getClass().getSimpleName(),
        message == null || message.isEmpty() ? null : message,
        Thread.currentThread().getName(),
        v.getStackTrace());
  }

  /** Keeps a violation; tells the listeners when it is the first of its kind and stack. */
  static void record(String type, String message, String thread, StackTraceElement[] trace) {
    List<String> stack = new ArrayList<>();
    for (StackTraceElement frame : trace) {
      // Robolectric's instrumented copy of each framework method ($$robo$$…) repeats its caller.
      if (frame.getMethodName().contains("$$robo$$")) continue;
      // StrictMode's and BlockGuard's own frames say nothing about where the app was.
      if (stack.isEmpty() && reporting(frame.getClassName())) continue;
      stack.add(frame.toString());
      if (stack.size() >= MAX_FRAMES) break;
    }
    // The simulator's own work on the main thread is not the app's violation; logcat may still
    // show StrictMode's line for it, as penaltyLog writes before the listener hears.
    if (simulatorsOwn(stack)) return;
    String key = type + "\n" + String.join("\n", stack);
    Kept entry;
    boolean first;
    synchronized (kept) {
      entry = kept.get(key);
      first = entry == null;
      if (first) {
        if (kept.size() >= MAX_KEPT) return;
        entry = new Kept(type, message, thread, stack);
        kept.put(key, entry);
      }
      entry.count++;
    }
    if (first) {
      JSONObject event = entry.json();
      for (Consumer<JSONObject> l : listeners) l.accept(event);
    }
  }

  /**
   * The {@code strictMode} command: {@code op} {@code list} (the default), {@code clear}, or {@code
   * enable} (the policies from now on, for a launch without {@code --strict-mode}; it runs on the
   * main thread, whose policy it sets).
   */
  public static JSONObject command(JSONObject c) {
    String op = c.optString("op", "list");
    switch (op) {
      case "enable":
        enable();
        return command(new JSONObject());
      case "list":
        JSONArray list = new JSONArray();
        int total = 0;
        synchronized (kept) {
          for (Kept k : kept.values()) {
            list.put(k.json());
            total += k.count;
          }
        }
        return new Protocol.Json()
            .put("enabled", enabled)
            .put("total", total)
            .put("violations", list)
            .object();
      case "clear":
        synchronized (kept) {
          kept.clear();
        }
        return new Protocol.Json().put("cleared", true).object();
      default:
        throw new IllegalArgumentException("strictMode op is list, clear or enable, not " + op);
    }
  }

  /**
   * Whether the first frame of [stack] that is not the platform's is the simulator's or
   * Robolectric's: work the app did not ask for. The app's own code (its libraries included) is
   * whatever else comes first.
   */
  static boolean simulatorsOwn(List<String> stack) {
    for (String frame : stack) {
      String at = frame.startsWith("java.base/") ? frame.substring("java.base/".length()) : frame;
      if (at.startsWith("org.robolectric.")) return true;
      for (String own : SIMULATOR_PACKAGES) if (at.startsWith(own)) return true;
      if (!platform(at)) return false;
    }
    return false;
  }

  /**
   * The simulator's runtime packages: not all of {@code ee.schimke.composeai.}, which apps (this
   * repository's samples among them) use too.
   */
  private static final String[] SIMULATOR_PACKAGES = {
    "ee.schimke.composeai.simulator.",
    "ee.schimke.composeai.cli.",
    "ee.schimke.composeai.leaks.",
    "ee.schimke.composeai.renderrun.",
    "ee.schimke.composeai.chromium.",
  };

  private static boolean platform(String frame) {
    for (String prefix :
        new String[] {
          "android.", "com.android.", "java.", "javax.", "jdk.", "sun.", "libcore.", "dalvik.",
          "kotlin.", "kotlinx.coroutines.",
        }) {
      if (frame.startsWith(prefix)) return true;
    }
    return false;
  }

  /** Whether [className] is StrictMode's own, reporting the violation rather than making it. */
  static boolean reporting(String className) {
    return className.startsWith("android.os.StrictMode")
        || className.startsWith("android.os.strictmode.")
        || className.startsWith("dalvik.system.BlockGuard")
        || className.startsWith("dalvik.system.CloseGuard")
        || className.equals("libcore.io.BlockGuardOs")
        || className.equals("java.lang.Throwable")
        || className.startsWith("ee.schimke.composeai.simulator.StrictModeWatch");
  }

  /** For tests. */
  static void reset() {
    synchronized (kept) {
      kept.clear();
    }
    listeners.clear();
  }
}
