package ee.schimke.composeai.simulator;

import android.graphics.Rect;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * The Compose tree, as Android Studio's Layout Inspector shows it: the composables that are on
 * screen, each with the part of the screen its layouts take, and how many times each has composed
 * since counting began.
 *
 * <p>Read from each {@code AndroidComposeView}'s composition through the runtime's public tooling
 * API ({@code CompositionData}, {@code CompositionGroup}), by reflection on the app's own Compose: a
 * group's {@code sourceInfo} names the composable ({@code C(Name)…:File.kt#hash}, which the
 * compiler emits and the runtime keeps once {@link #collectSourceInformation} is on), its {@code
 * node} is a {@code LayoutNode} whose bounds it reports. Subcompositions (a lazy list's items,
 * {@code BoxWithConstraints}) are joined under the composable that holds them. A composable that
 * draws nothing (an effect, a {@code remember}) is left out.
 *
 * <p>Counting installs a {@code CompositionTracer}: the compiler calls it each time a composable's
 * body runs, with the same key as its group, so a count is per call site (each item of a list
 * adds to the one count), as Compose's composition tracing sees it. It also names a composable
 * whose source information was not kept (a runtime before 1.10).
 */
public final class ComposeTree {

  private static final int MAX_NODES = 6000;
  private static final int MAX_DEPTH = 600;
  private static final int MAX_GROUPS = 400_000;

  /** Packages whose composables are a library's, not the app's: hidden unless asked for. */
  private static final String[] LIBRARY_PACKAGES = {
    "androidx.",
    "kotlin.",
    "kotlinx.",
    "com.google.accompanist.",
    "com.google.android.material.",
    "com.google.maps.android.",
    "coil.",
    "coil3.",
    "com.airbnb.lottie.",
  };

  private static volatile boolean counting;
  private static volatile long countingSince;
  private static final Map<Integer, Integer> counts = new ConcurrentHashMap<>();
  private static final Map<Integer, String> traceInfo = new ConcurrentHashMap<>();
  private static Object tracer;

  private ComposeTree() {}

  /**
   * Keeps composables' names from the first composition on: a runtime from 1.10 records a group's
   * source information only when asked ({@code Composer.setDiagnosticStackTraceEnabled}, which also
   * adds the composables to a crash's stack trace). Before the app composes anything.
   */
  public static void collectSourceInformation(ClassLoader loader) {
    try {
      Class<?> composer = Class.forName("androidx.compose.runtime.Composer", false, loader);
      Object companion = composer.getField("Companion").get(null);
      companion
          .getClass()
          .getMethod("setDiagnosticStackTraceEnabled", boolean.class)
          .invoke(companion, true);
    } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
      // No Compose in the app, or a runtime without the switch.
    }
  }

  /** Whether recompositions are being counted. */
  public static boolean counting() {
    return counting;
  }

  /**
   * Starts counting each composable's compositions from zero ([on]), or stops. The tracer the app
   * had (Perfetto's composition tracing) keeps its events.
   */
  public static synchronized void count(boolean on, ClassLoader loader)
      throws ReflectiveOperationException {
    counts.clear();
    if (on && tracer == null) tracer = install(loader);
    counting = on;
    countingSince = on ? System.currentTimeMillis() : 0;
  }

  private static Object install(ClassLoader loader) throws ReflectiveOperationException {
    Class<?> type = Class.forName("androidx.compose.runtime.CompositionTracer", false, loader);
    Object previous = null;
    try {
      Field field =
          Class.forName("androidx.compose.runtime.ComposerKt", true, loader)
              .getDeclaredField("compositionTracer");
      field.setAccessible(true);
      previous = field.get(null);
    } catch (ReflectiveOperationException | RuntimeException e) {
      // Another runtime's layout: no tracer of the app's to keep.
    }
    Object before = previous;
    Object proxy =
        Proxy.newProxyInstance(
            loader,
            new Class<?>[] {type},
            (self, method, args) -> {
              switch (method.getName()) {
                case "isTraceInProgress":
                  return counting
                      || (before != null && Boolean.TRUE.equals(method.invoke(before, args)));
                case "traceEventStart":
                  if (counting && args != null && args.length > 0 && args[0] instanceof Integer) {
                    int key = (Integer) args[0];
                    counts.merge(key, 1, Integer::sum);
                    Object info = args[args.length - 1];
                    if (info instanceof String) traceInfo.putIfAbsent(key, (String) info);
                  }
                  if (before != null) method.invoke(before, args);
                  return null;
                case "traceEventEnd":
                  if (before != null) method.invoke(before, args);
                  return null;
                case "hashCode":
                  return System.identityHashCode(self);
                case "equals":
                  return args != null && args[0] == self;
                case "toString":
                  return "simulator recomposition counter";
                default:
                  return before != null ? method.invoke(before, args) : null;
              }
            });
    Class<?> composer = Class.forName("androidx.compose.runtime.Composer", false, loader);
    Object companion = composer.getField("Companion").get(null);
    companion.getClass().getMethod("setTracer", type).invoke(companion, proxy);
    return proxy;
  }

  /** The Compose tree of each Compose view in [roots] (window roots, bottom-most first). */
  public static JSONObject snapshot(List<View> roots) {
    ComposeTree.Walk walk = new ComposeTree.Walk();
    JSONArray views = new JSONArray();
    for (View root : roots) walk.views(root, views);
    Protocol.Json json = new Protocol.Json().put("roots", views).put("counting", counting);
    if (counting) json.put("countingSince", countingSince);
    json.put("named", walk.named);
    if (walk.truncated) json.put("truncated", true);
    return json.object();
  }

  /** The {@code Composer} of a Compose host view, or null; see {@link Walk#composerOf}. */
  static Object composerOf(View host) {
    return new Walk().composerOf(host);
  }

  /** One read of the tree: what it has visited, and the reflection it resolved on the way. */
  private static final class Walk {
    final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    final Map<Class<?>, Map<String, Method>> methods = new HashMap<>();
    Map<String, String> packages;
    ClassLoader loader;
    Method boundsInWindow;
    int count;
    int visited;
    boolean named;
    boolean truncated;
    int offsetX;
    int offsetY;

    /** The bounds of a group's own node and every node under it, in screen pixels. */
    final class Out {
      final List<JSONObject> nodes = new ArrayList<>();
      Rect bounds;

      void add(Rect r) {
        if (r == null || r.isEmpty()) return;
        if (bounds == null) bounds = new Rect(r);
        else bounds.union(r);
      }
    }

    void views(View view, JSONArray out) {
      if (!view.isShown()) return;
      if (isComposeHost(view)) {
        Object composer = composerOf(view);
        if (composer != null && seen.add(composer)) {
          loader = view.getClass().getClassLoader();
          int[] at = new int[2];
          view.getLocationOnScreen(at);
          // Bounds are read in window coordinates, which a ComposeView nested in an AndroidView
          // (a composition this one holds) shares with it; the window's place on screen is added.
          int[] inWindow = new int[2];
          view.getLocationInWindow(inWindow);
          offsetX = at[0] - inWindow[0];
          offsetY = at[1] - inWindow[1];
          Out top = new Out();
          composition(composer, top, 0);
          if (!top.nodes.isEmpty()) {
            JSONArray kids = new JSONArray();
            for (JSONObject node : top.nodes) kids.put(node);
            Rect bounds = new Rect(at[0], at[1], at[0] + view.getWidth(), at[1] + view.getHeight());
            out.put(
                new Protocol.Json()
                    .put("name", view.getClass().getSimpleName())
                    .put("view", true)
                    .put("bounds", box(bounds))
                    .put("children", kids)
                    .object());
          }
        }
      }
      // A ComposeView inside an AndroidView: its composition, when the outer one holds it, has
      // been read already (seen).
      if (view instanceof ViewGroup) {
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) views(group.getChildAt(i), out);
      }
    }

    void composition(Object composer, Out out, int depth) {
      Object data = call(composer, "getCompositionData");
      if (data == null) return;
      for (Object group : iterable(call(data, "getCompositionGroups"))) group(group, out, depth);
    }

    void group(Object group, Out out, int depth) {
      if (count >= MAX_NODES || depth > MAX_DEPTH || ++visited > MAX_GROUPS) {
        truncated = true;
        return;
      }
      Out inner = new Out();
      inner.add(bounds(call(group, "getNode")));
      for (Object child : iterable(call(group, "getCompositionGroups"))) {
        group(child, inner, depth + 1);
      }
      // The compositions it holds: a SubcomposeLayout's (a lazy list's items), an AndroidView's.
      // The slot is the composer's CompositionContextImpl (1.12), or the holder remembering it.
      for (Object slot : iterable(call(group, "getData"))) {
        if (slot == null) continue;
        String type = slot.getClass().getName();
        Object context =
            type.endsWith("CompositionContextImpl")
                ? slot
                : type.endsWith("CompositionContextHolder") ? field(slot, "ref") : null;
        Object composers = context == null ? null : field(context, "composers");
        // Held in a set: placed as they are drawn instead, top to bottom, then start to end.
        Out held = new Out();
        for (Object composer : iterable(composers)) {
          if (composer != null && seen.add(composer)) composition(composer, held, depth + 1);
        }
        held.nodes.sort(
            (a, b) -> {
              JSONArray p = a.optJSONArray("bounds");
              JSONArray q = b.optJSONArray("bounds");
              int byTop = Integer.compare(p.optInt(1), q.optInt(1));
              return byTop != 0 ? byTop : Integer.compare(p.optInt(0), q.optInt(0));
            });
        inner.nodes.addAll(held.nodes);
        inner.add(held.bounds);
      }
      Object key = call(group, "getKey");
      String[] name = name((String) call(group, "getSourceInfo"), key);
      if (name != null && inner.bounds != null) {
        count++;
        Protocol.Json json = new Protocol.Json().put("name", name[0]);
        if (name[1] != null) json.put("file", name[1]);
        if (name[3] != null) json.put("line", Integer.parseInt(name[3]));
        String pkg = name[2];
        if (pkg != null) json.put("package", pkg);
        if (pkg != null && library(pkg)) json.put("lib", true);
        if (key instanceof Integer) {
          json.put("key", key);
          if (counting) json.put("count", counts.getOrDefault((Integer) key, 0));
        }
        json.put("bounds", box(inner.bounds));
        if (!inner.nodes.isEmpty()) {
          JSONArray kids = new JSONArray();
          for (JSONObject node : inner.nodes) kids.put(node);
          json.put("children", kids);
        }
        out.nodes.add(json.object());
      } else {
        out.nodes.addAll(inner.nodes);
      }
      out.add(inner.bounds);
    }

    /**
     * {name, file, package, line} of a group that is a composable's call, from its source
     * information or, for one that has none, from what the tracer was told; null for any other
     * group (a lambda's, a {@code key}'s).
     */
    String[] name(String sourceInfo, Object key) {
      String[] traced = traced(key instanceof Integer ? traceInfo.get(key) : null);
      if (sourceInfo == null) return traced;
      String[] call = sourceCall(sourceInfo);
      if (call == null) return null;
      named = true;
      String pkg = call[2] == null ? null : packageOf(call[2]);
      String file = call[1];
      if (traced != null) {
        if (pkg == null) pkg = traced[2];
        if (file == null) file = traced[1];
      }
      return new String[] {call[0], file, pkg, traced != null ? traced[3] : null};
    }

    /**
     * The package a source information's hash names: the compiler writes the package's {@code
     * hashCode()}, made positive, in base 36. Matched against the packages the app has loaded,
     * which include every one with a composable that has run.
     */
    String packageOf(String hash) {
      if (packages == null) {
        packages = new HashMap<>();
        for (ClassLoader l = loader; l != null; l = l.getParent()) {
          for (Package p : l.getDefinedPackages()) {
            packages.putIfAbsent(packageHash(p.getName()), p.getName());
          }
        }
        for (Package p : Package.getPackages()) {
          packages.putIfAbsent(packageHash(p.getName()), p.getName());
        }
      }
      return packages.get(hash);
    }

    Rect bounds(Object node) {
      if (node == null) return null;
      Object placed = call(node, "isPlaced");
      if (!Boolean.TRUE.equals(placed)) return null;
      Object coordinates = call(node, "getCoordinates");
      if (coordinates == null || !Boolean.TRUE.equals(call(coordinates, "isAttached"))) return null;
      try {
        if (boundsInWindow == null) {
          ClassLoader l = node.getClass().getClassLoader();
          boundsInWindow =
              Class.forName("androidx.compose.ui.layout.LayoutCoordinatesKt", false, l)
                  .getMethod(
                      "boundsInWindow",
                      Class.forName("androidx.compose.ui.layout.LayoutCoordinates", false, l));
        }
        Object rect = boundsInWindow.invoke(null, coordinates);
        float l = (Float) call(rect, "getLeft");
        float t = (Float) call(rect, "getTop");
        float r = (Float) call(rect, "getRight");
        float b = (Float) call(rect, "getBottom");
        return new Rect(
            offsetX + Math.round(l),
            offsetY + Math.round(t),
            offsetX + Math.round(r),
            offsetY + Math.round(b));
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        return null;
      }
    }

    /** A view that hosts a composition: Compose's {@code AndroidComposeView}. */
    boolean isComposeHost(View view) {
      for (Class<?> c = view.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
        if (c.getName().equals("androidx.compose.ui.platform.AndroidComposeView")) return true;
      }
      return false;
    }

    /**
     * The composer of an {@code AndroidComposeView}'s composition: the {@code
     * WrappedComposition} its {@code AbstractComposeView} parent keeps (a {@code ComposeView}, a
     * dialog's or a popup's layout) or that it carries as a tag, then the {@code Composer} its
     * {@code CompositionImpl} holds.
     */
    Object composerOf(View host) {
      Object wrapped = null;
      ViewParent parent = host.getParent();
      if (parent != null) wrapped = field(parent, "composition");
      if (wrapped == null || !wrapped.getClass().getName().endsWith("WrappedComposition")) {
        wrapped = null;
        Object tags = field(host, "mKeyedTags");
        if (tags instanceof android.util.SparseArray) {
          android.util.SparseArray<?> array = (android.util.SparseArray<?>) tags;
          for (int i = 0; i < array.size(); i++) {
            Object tag = array.valueAt(i);
            if (tag != null && tag.getClass().getName().endsWith("WrappedComposition")) {
              wrapped = tag;
              break;
            }
          }
        }
      }
      Object original = wrapped == null ? null : field(wrapped, "original");
      if (original == null) return null;
      Class<?> composerType;
      try {
        composerType =
            Class.forName(
                "androidx.compose.runtime.Composer", false, original.getClass().getClassLoader());
      } catch (ClassNotFoundException e) {
        return null;
      }
      for (Class<?> c = original.getClass(); c != null; c = c.getSuperclass()) {
        for (Field f : c.getDeclaredFields()) {
          if (java.lang.reflect.Modifier.isStatic(f.getModifiers())) continue;
          try {
            f.setAccessible(true);
            Object value = f.get(original);
            if (composerType.isInstance(value)) return value;
          } catch (ReflectiveOperationException | RuntimeException e) {
            // Not readable: not the composer.
          }
        }
      }
      return null;
    }

    Object call(Object target, String name) {
      if (target == null) return null;
      Map<String, Method> byName = methods.computeIfAbsent(target.getClass(), k -> new HashMap<>());
      Method method = byName.get(name);
      if (method == null && !byName.containsKey(name)) {
        try {
          method = target.getClass().getMethod(name);
          method.setAccessible(true);
        } catch (ReflectiveOperationException | RuntimeException e) {
          method = null;
        }
        byName.put(name, method);
      }
      if (method == null) return null;
      try {
        return method.invoke(target);
      } catch (ReflectiveOperationException | RuntimeException e) {
        return null;
      }
    }
  }

  /**
   * {name, file, package hash} of a composable's call from its group's source information: {@code
   * C(Name)P(…)12@345L6:File.kt#pkghash}, {@code CC(Name)…} when inline. Null for a group that is
   * not a named call (a lambda's {@code C12@345L6:File.kt#…}). The parameters ({@code P(…)}) may
   * hold {@code :} and {@code #} of their own, so the file is read after the last {@code )}.
   */
  static String[] sourceCall(String sourceInfo) {
    int start = sourceInfo.startsWith("CC(") ? 3 : sourceInfo.startsWith("C(") ? 2 : -1;
    if (start < 0) return null;
    int end = sourceInfo.indexOf(')', start);
    if (end <= start) return null;
    String file = null;
    String hash = null;
    String tail = sourceInfo.substring(sourceInfo.lastIndexOf(')') + 1);
    int colon = tail.lastIndexOf(':');
    if (colon >= 0) {
      int mark = tail.indexOf('#', colon);
      file = mark < 0 ? tail.substring(colon + 1) : tail.substring(colon + 1, mark);
      if (mark >= 0 && mark + 1 < tail.length()) hash = tail.substring(mark + 1);
      if (file.isEmpty()) file = null;
    }
    return new String[] {sourceInfo.substring(start, end), file, hash};
  }

  /** The hash the compiler writes for a package: its {@code hashCode()}, made positive, base 36. */
  static String packageHash(String pkg) {
    return Integer.toString(Math.abs(pkg.hashCode()), 36);
  }

  /** {name, file, package, line} from a tracer's {@code pkg.Name (File.kt:12)}. */
  static String[] traced(String info) {
    if (info == null) return null;
    int space = info.indexOf(" (");
    String fq = space < 0 ? info : info.substring(0, space);
    if (fq.contains("<") || fq.contains("$") || fq.contains("lambda")) return null;
    int dot = fq.lastIndexOf('.');
    String name = fq.substring(dot + 1);
    if (name.isEmpty()) return null;
    String file = null;
    String line = null;
    if (space >= 0 && info.endsWith(")")) {
      String where = info.substring(space + 2, info.length() - 1);
      int colon = where.lastIndexOf(':');
      file = colon < 0 ? where : where.substring(0, colon);
      if (colon >= 0 && where.substring(colon + 1).matches("\\d+")) {
        line = where.substring(colon + 1);
      }
    }
    return new String[] {name, file, dot < 0 ? null : fq.substring(0, dot), line};
  }

  static boolean library(String pkg) {
    String dotted = pkg + ".";
    for (String prefix : LIBRARY_PACKAGES) {
      if (dotted.startsWith(prefix)) return true;
    }
    return false;
  }

  private static JSONArray box(Rect r) {
    return new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom);
  }

  /** A field of [target]'s class or a superclass, by name; null where there is none. */
  static Object field(Object target, String name) {
    for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
      try {
        Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
      } catch (NoSuchFieldException e) {
        // Up a class.
      } catch (ReflectiveOperationException | RuntimeException e) {
        return null;
      }
    }
    return null;
  }

  /** [value] as something to iterate: a collection, or a {@code ScatterSet} as its set. */
  @SuppressWarnings("unchecked")
  static Iterable<Object> iterable(Object value) {
    if (value == null) return Collections.emptyList();
    if (value instanceof Iterable) return (Iterable<Object>) value;
    try {
      Object set = value.getClass().getMethod("asSet").invoke(value);
      if (set instanceof Iterable) return (Iterable<Object>) set;
    } catch (ReflectiveOperationException | RuntimeException e) {
      // Not a collection.
    }
    return Collections.emptyList();
  }
}
