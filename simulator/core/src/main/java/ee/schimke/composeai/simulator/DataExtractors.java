package ee.schimke.composeai.simulator;

import android.view.View;
import android.view.ViewGroup;
import java.io.File;
import java.lang.reflect.Method;
import java.net.MalformedURLException;
import java.net.URL;
import java.net.URLClassLoader;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.ServiceLoader;
import java.util.Set;
import java.util.WeakHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.json.JSONTokener;

/**
 * compose-preview-daemon's data products, run on the app's screen: each extractor jar in {@code
 * lib-extractors/} that registers a {@code DataExtractor} (the daemon's {@code data-extractor-api})
 * under {@code META-INF/services} is a kind, found by {@link ServiceLoader} and run per Compose
 * root, so a new product needs a jar and nothing here.
 *
 * <p>The extractors are the daemon's own code, written against Compose, so they run against the
 * app's: their loader's parent is the app's, and only their own classes (and the kotlinx
 * serialization they write JSON with, whatever version the app has of it) are read from the jars
 * first. Everything else, Kotlin and Compose included, is the app's, and a class an R8-shrunk app
 * dropped is read from the jars after all. The SPI is reached by reflection, so the simulator needs
 * no copy of it: its boundary is {@code Map<String, Object>} in and a JSON string out.
 */
public final class DataExtractors {
  /** The directory of extractor jars, over the one beside {@code lib-simulator/}. */
  public static final String DIR_PROPERTY = "composeai.cli.libExtractorsDir";

  static final String SPI = "ee.schimke.composeai.data.extractor.DataExtractor";

  /** The packages read from the extractor jars before the app's. */
  private static final String[] OWN = {"ee.schimke.composeai.", "kotlinx.serialization."};

  private static final Map<ClassLoader, Map<String, Object>> loaded = new WeakHashMap<>();

  private DataExtractors() {}

  /**
   * Without [kind], the kinds there are; with it, that kind's payload for each Compose root in
   * [roots] (window roots, bottom-most first), with the root's place on screen.
   */
  public static JSONObject command(List<View> roots, ClassLoader app, String kind) {
    List<View> hosts = new ArrayList<>();
    Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    for (View root : roots) composeHosts(root, hosts, seen);
    // Compose's classes are those of the views, which may not be the app's loader's own.
    ClassLoader loader = hosts.isEmpty() ? app : hosts.get(0).getClass().getClassLoader();
    List<File> jars = jars();
    Protocol.Json out = new Protocol.Json();
    if (jars.isEmpty()) {
      return out.put("kinds", new JSONArray())
          .put("reason", "no extractor jars (lib-extractors/, or -D" + DIR_PROPERTY + ")")
          .object();
    }
    Map<String, Object> extractors;
    try {
      extractors = extractors(loader, jars);
    } catch (RuntimeException | LinkageError e) {
      return out.put("kinds", new JSONArray()).put("error", describe(e)).object();
    }
    if (kind == null) {
      JSONArray kinds = new JSONArray();
      for (Map.Entry<String, Object> e : extractors.entrySet()) {
        kinds.put(
            new Protocol.Json()
                .put("kind", e.getKey())
                .put("schemaVersion", schemaVersion(e.getValue()))
                .object());
      }
      return out.put("kinds", kinds).object();
    }
    Object extractor = extractors.get(kind);
    if (extractor == null) {
      throw new IllegalArgumentException(
          "no extractor for kind '" + kind + "'; there are " + extractors.keySet());
    }
    JSONArray payloads = new JSONArray();
    for (View host : hosts) payloads.put(run(extractor, host));
    return out.put("kind", kind)
        .put("schemaVersion", schemaVersion(extractor))
        .put("roots", payloads)
        .object();
  }

  private static JSONObject run(Object extractor, View host) {
    int[] at = new int[2];
    host.getLocationOnScreen(at);
    Protocol.Json root =
        new Protocol.Json()
            .put("name", host.getClass().getSimpleName())
            .put(
                "bounds",
                new JSONArray(
                    Arrays.asList(at[0], at[1], at[0] + host.getWidth(), at[1] + host.getHeight())));
    try {
      Method extract = extractor.getClass().getMethod("extract", Map.class);
      String json = (String) extract.invoke(extractor, context(host));
      if (json != null) root.put("payload", new JSONTokener(json).nextValue());
    } catch (java.lang.reflect.InvocationTargetException e) {
      root.put("error", describe(e.getCause()));
    } catch (ReflectiveOperationException | JSONException | RuntimeException | LinkageError e) {
      root.put("error", describe(e));
    }
    return root.object();
  }

  /** The daemon's {@code DataExtractorKeys} for [host]: its semantics root, slot table, scale. */
  static Map<String, Object> context(View host) throws ReflectiveOperationException {
    Map<String, Object> context = new HashMap<>();
    Object owner = host.getClass().getMethod("getSemanticsOwner").invoke(host);
    context.put(
        "semanticsRoot", owner.getClass().getMethod("getUnmergedRootSemanticsNode").invoke(owner));
    Object composer = ComposeTree.composerOf(host);
    if (composer != null) {
      Method data = composer.getClass().getMethod("getCompositionData");
      data.setAccessible(true);
      Object tables = data.invoke(composer);
      if (tables != null) context.put("slotTables", Collections.singletonList(tables));
    }
    context.put("density", host.getResources().getDisplayMetrics().density);
    context.put("fontScale", host.getResources().getConfiguration().fontScale);
    return context;
  }

  /** The extractors in [jars], by kind, loaded once per app loader. */
  static synchronized Map<String, Object> extractors(ClassLoader app, List<File> jars) {
    Map<String, Object> byKind = loaded.get(app);
    if (byKind != null) return byKind;
    URL[] urls = new URL[jars.size()];
    for (int i = 0; i < urls.length; i++) {
      try {
        urls[i] = jars.get(i).toURI().toURL();
      } catch (MalformedURLException e) {
        throw new IllegalStateException(e);
      }
    }
    ClassLoader loader = new ExtractorLoader(urls, app);
    Class<?> spi;
    try {
      spi = Class.forName(SPI, true, loader);
    } catch (ClassNotFoundException e) {
      throw new IllegalStateException("the extractor jars have no " + SPI, e);
    }
    byKind = new LinkedHashMap<>();
    for (Object extractor : ServiceLoader.load(spi, loader)) {
      try {
        String kind = (String) extractor.getClass().getMethod("getKind").invoke(extractor);
        byKind.putIfAbsent(kind, extractor);
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }
    loaded.put(app, byKind);
    return byKind;
  }

  private static int schemaVersion(Object extractor) {
    try {
      return (Integer) extractor.getClass().getMethod("getSchemaVersion").invoke(extractor);
    } catch (ReflectiveOperationException e) {
      return 0;
    }
  }

  /**
   * The extractor jars: [DIR_PROPERTY]'s, else {@code lib-extractors/} beside the distribution's
   * {@code lib-simulator/}, found on the class path (the sandbox's loader gives its classes no code
   * source).
   */
  static List<File> jars() {
    File dir = null;
    String property = System.getProperty(DIR_PROPERTY);
    if (property != null && !property.isEmpty()) {
      dir = new File(property);
    } else {
      String classPath = System.getProperty("java.class.path", "");
      for (String entry : classPath.split(File.pathSeparator)) {
        File parent = new File(entry).getAbsoluteFile().getParentFile();
        if (parent != null && parent.getName().equals("lib-simulator")) {
          dir = new File(parent.getParentFile(), "lib-extractors");
          break;
        }
      }
    }
    List<File> jars = new ArrayList<>();
    File[] files = dir == null ? null : dir.listFiles();
    if (files == null) return jars;
    for (File f : files) if (f.isFile() && f.getName().endsWith(".jar")) jars.add(f);
    jars.sort(null);
    return jars;
  }

  private static void composeHosts(View view, List<View> out, Set<Object> seen) {
    if (!view.isShown()) return;
    if (isComposeHost(view) && seen.add(view)) out.add(view);
    if (view instanceof ViewGroup) {
      ViewGroup group = (ViewGroup) view;
      for (int i = 0; i < group.getChildCount(); i++) composeHosts(group.getChildAt(i), out, seen);
    }
  }

  private static boolean isComposeHost(View view) {
    for (Class<?> c = view.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
      if (c.getName().equals("androidx.compose.ui.platform.AndroidComposeView")) return true;
    }
    return false;
  }

  private static String describe(Throwable e) {
    return e.getClass().getName() + (e.getMessage() == null ? "" : ": " + e.getMessage());
  }

  /**
   * The app's classes first, except [OWN]'s, which are the jars' first; and a class the app does
   * not have (R8 removed what it did not use) from the jars.
   *
   * <p>The app's classes come from dex, whose member names cannot hold the {@code -} Kotlin
   * mangles value-class members with ({@code Offset.getX-impl}, {@code Result.constructor-impl}):
   * there they read {@code _}. The extractors are compiled for the JVM, so as each is read its calls
   * into the app's classes are renamed to match, where the app's class has no member of the JVM name.
   */
  static final class ExtractorLoader extends URLClassLoader {
    static {
      ClassLoader.registerAsParallelCapable();
    }

    private final Map<String, Boolean> dashed = new java.util.concurrent.ConcurrentHashMap<>();

    ExtractorLoader(URL[] urls, ClassLoader app) {
      super(urls, app);
    }

    @Override
    protected Class<?> loadClass(String name, boolean resolve) throws ClassNotFoundException {
      if (!own(name)) return super.loadClass(name, resolve);
      synchronized (getClassLoadingLock(name)) {
        Class<?> c = findLoadedClass(name);
        if (c == null) {
          try {
            c = findClass(name);
          } catch (ClassNotFoundException e) {
            return super.loadClass(name, resolve);
          }
        }
        if (resolve) resolveClass(c);
        return c;
      }
    }

    @Override
    protected Class<?> findClass(String name) throws ClassNotFoundException {
      URL url = findResource(name.replace('.', '/') + ".class");
      if (url == null) throw new ClassNotFoundException(name);
      byte[] bytes;
      try (java.io.InputStream in = url.openStream()) {
        bytes = in.readAllBytes();
      } catch (java.io.IOException e) {
        throw new ClassNotFoundException(name, e);
      }
      org.objectweb.asm.ClassReader reader = new org.objectweb.asm.ClassReader(bytes);
      org.objectweb.asm.ClassWriter writer = new org.objectweb.asm.ClassWriter(0);
      reader.accept(
          new org.objectweb.asm.commons.ClassRemapper(
              writer,
              new org.objectweb.asm.commons.Remapper() {
                @Override
                public String mapMethodName(String owner, String method, String descriptor) {
                  if (method.indexOf('-') < 0 || owner.startsWith("[")) return method;
                  return appSpellsDashed(owner, method) ? method : method.replace('-', '_');
                }
              }),
          0);
      byte[] out = writer.toByteArray();
      return defineClass(name, out, 0, out.length);
    }

    /**
     * Whether [owner] is the jars' own, or the app's and has [method] as the JVM spells it. Asked
     * of the app's loader only, so reading one class never loads another of the jars'.
     */
    private boolean appSpellsDashed(String owner, String method) {
      String name = owner.replace('/', '.');
      if (own(name)) return true;
      return dashed.computeIfAbsent(
          owner + '.' + method,
          k -> {
            Class<?> c;
            try {
              c = Class.forName(name, false, getParent());
            } catch (ClassNotFoundException | LinkageError e) {
              return true; // Not the app's: the jars' copy, as compiled.
            }
            return declares(c, method, new java.util.HashSet<>());
          });
    }

    private static boolean declares(Class<?> c, String method, Set<Class<?>> seen) {
      if (c == null || !seen.add(c)) return false;
      try {
        for (Method m : c.getDeclaredMethods()) if (m.getName().equals(method)) return true;
      } catch (LinkageError e) {
        return false;
      }
      if (declares(c.getSuperclass(), method, seen)) return true;
      for (Class<?> i : c.getInterfaces()) if (declares(i, method, seen)) return true;
      return false;
    }

    static boolean own(String name) {
      for (String prefix : OWN) if (name.startsWith(prefix)) return true;
      return false;
    }
  }
}
