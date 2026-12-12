package ee.schimke.composeai.simulator;

import android.content.Context;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * The cross-platform framework an app is written in, as its own classes show it: React Native when
 * it has React Native's bridge, Flutter when it has Flutter's embedding. Inspectors offer a
 * framework's own state (React Native's MMKV stores, for one) only for an app built with it, so a
 * native app sees none of it.
 *
 * <p>Asked of the app's class loader without initialising anything, and remembered per loader.
 */
public final class AppFrameworks {

  /** React Native ({@code com.facebook.react}). */
  public static final String REACT_NATIVE = "react-native";

  /** Flutter ({@code io.flutter.embedding}). */
  public static final String FLUTTER = "flutter";

  private static final String[] REACT_NATIVE_CLASSES = {
    "com.facebook.react.bridge.ReactContext", "com.facebook.react.ReactApplication",
  };

  private static final String[] FLUTTER_CLASSES = {
    "io.flutter.embedding.engine.FlutterEngine", "io.flutter.embedding.android.FlutterActivity",
  };

  /** By loader; {@code ""} for none. */
  private static final Map<ClassLoader, String> SEEN = new WeakHashMap<>();

  private AppFrameworks() {}

  /** {@link #REACT_NATIVE}, {@link #FLUTTER}, or null for an app built with neither. */
  public static String of(Context context) {
    Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
    // The Application subclass is the APK's, so its loader has the app's classes.
    ClassLoader loader = app.getClass().getClassLoader();
    if (loader == null) loader = context.getClassLoader();
    if (loader == null) return null;
    synchronized (SEEN) {
      String known = SEEN.get(loader);
      if (known == null) {
        String found = detect(loader, context.getClassLoader());
        known = found == null ? "" : found;
        SEEN.put(loader, known);
      }
      return known.isEmpty() ? null : known;
    }
  }

  /** Whether [context]'s app is built with [framework]. */
  public static boolean is(Context context, String framework) {
    return framework.equals(of(context));
  }

  static String detect(ClassLoader... loaders) {
    if (hasAny(loaders, REACT_NATIVE_CLASSES)) return REACT_NATIVE;
    if (hasAny(loaders, FLUTTER_CLASSES)) return FLUTTER;
    return null;
  }

  private static boolean hasAny(ClassLoader[] loaders, String[] names) {
    for (ClassLoader loader : loaders) {
      if (loader == null) continue;
      for (String name : names) {
        try {
          loader.loadClass(name); // loaded, not initialised
          return true;
        } catch (ClassNotFoundException | LinkageError e) {
          // Not this one.
        }
      }
    }
    return false;
  }
}
