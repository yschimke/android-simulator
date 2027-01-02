package ee.schimke.composeai.simulator.apksim.inspect;

import android.app.Activity;
import android.app.Application;
import dev.apksim.plugin.ApksimPlugin;
import java.security.CodeSource;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.Predicate;
import java.util.regex.Pattern;

/**
 * A stack as the app would have it on a device: from the framework method it called down to where the platform calls the
 * app, without the shadows, the instrumented copies and what runs the app under it.
 */
public final class AppStack {
  /** The frames, the call first, and which of them is the app's nearest. */
  public final List<String> stack;
  public final int app;

  private static volatile Application application;

  public static void install(Application application) {
    AppStack.application = application;
  }

  private AppStack(List<String> stack, int app) {
    this.stack = stack;
    this.app = app;
  }

  /** Of [trace], without the classes on top that [reports] names; null when no code of the app is in it. */
  public static AppStack of(StackTraceElement[] trace, Predicate<String> reports) {
    List<String> stack = new ArrayList<>();
    int app = -1;
    for (StackTraceElement f : trace) {
      String c = f.getClassName();
      // An instrumented framework method runs as a copy ($$robo$$...) under a frame of its own name.
      if (f.getMethodName().contains("$$robo$$") || stack.isEmpty() && reports.test(c) || shadow(c)) continue;
      if (!platform(c)) {
        if (ours(c)) break;
        if (app < 0) app = stack.size();
      }
      stack.add(f.toString());
    }
    return app < 0 ? null : new AppStack(stack, app);
  }

  /** What tells one place in the app from another: its frames from the nearest on. */
  public String place() {
    return String.join("\n", stack.subList(app, stack.size()));
  }

  public List<String> first(int max) {
    return stack.size() > max ? List.copyOf(stack.subList(0, max)) : stack;
  }

  private static final Pattern SHADOW = Pattern.compile("[.$]Shadow[A-Z]");

  private static boolean shadow(String c) {
    return c.startsWith("org.robolectric.shadows.") || c.startsWith("org.robolectric.util.reflector.") || c.startsWith("dev.apksim.") && SHADOW.matcher(c).find();
  }

  private static boolean platform(String c) {
    // An app has libraries of that name too (com.android.volley, com.android.billingclient).
    if (c.startsWith("com.android.")) return from(Activity.class, c) != From.ELSEWHERE;
    for (String p : PLATFORM) if (c.startsWith(p)) return true;
    return false;
  }

  private static final String[] PLATFORM = {
    "android.", "java.", "javax.", "jdk.", "sun.", "libcore.", "dalvik.", "kotlin.", "kotlinx.coroutines."
  };

  /**
   * Robolectric's, apksim's or our plugins'. apksim's by where the class is from, not the package alone, as an app may
   * be called dev.apksim.something.
   */
  private static boolean ours(String c) {
    if (c.startsWith("org.robolectric.") || c.startsWith(OURS)) return true;
    return c.startsWith("dev.apksim.") && from(ApksimPlugin.class, c) != From.ELSEWHERE;
  }

  private static final String OURS = "ee.schimke.composeai.simulator.apksim.";

  private enum From {
    SAME,
    /** Made at run time. */
    NOWHERE,
    ELSEWHERE
  }

  private static final Map<String, From> FROM = new ConcurrentHashMap<>();

  /** Whether the class named [c] comes from the jar that [known] does. A package is asked with one [known] only. */
  private static From from(Class<?> known, String c) {
    return FROM.computeIfAbsent(c, name -> {
      Application app = application;
      ClassLoader loader = app != null ? app.getClassLoader() : Thread.currentThread().getContextClassLoader();
      try {
        CodeSource source = Class.forName(name, false, loader).getProtectionDomain().getCodeSource();
        CodeSource same = known.getProtectionDomain().getCodeSource();
        if (source == null || same == null) return From.NOWHERE;
        return source.getLocation().equals(same.getLocation()) ? From.SAME : From.ELSEWHERE;
      } catch (ClassNotFoundException | LinkageError e) {
        return From.NOWHERE;
      }
    });
  }
}
