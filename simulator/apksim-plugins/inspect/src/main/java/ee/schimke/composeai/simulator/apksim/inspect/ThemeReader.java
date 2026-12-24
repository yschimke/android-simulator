package ee.schimke.composeai.simulator.apksim.inspect;

import android.content.Context;
import android.graphics.Rect;
import android.util.TypedValue;
import android.view.View;
import android.view.ViewGroup;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * `ui theme`: the Material themes the layouts on screen were composed under, with every color, type style and shape as the
 * app resolved it, and the fonts its text asked for (README.md).
 *
 * <p>Read by reflection from Compose's layout tree, so it needs no `ui names on`: each LayoutNode carries the
 * CompositionLocalMap it was composed with, and that map answers what MaterialTheme provided there (LocalColorScheme,
 * LocalTypography, LocalShapes; Material 3, Material and Wear's two). Tokens are read by their getters' types: a color is
 * a packed Color, a type role a TextStyle, a shape a Shape. A minified app has none of these names and answers no theme.
 */
final class ThemeReader {
  private static final int MAX_NODES = 20_000;
  private static final int MAX_SAMPLES = 3;

  /**
   * Where each system's theme is: the getters of its color, typography and shapes locals, or of the one local that holds
   * all three (Material 3 since 1.5).
   */
  private static final String[][] SYSTEMS = {
    {"material3", "androidx.compose.material3.MaterialTheme#getLocalMaterialTheme"},
    {
      "material3",
      "androidx.compose.material3.ColorSchemeKt#getLocalColorScheme",
      "androidx.compose.material3.TypographyKt#getLocalTypography",
      "androidx.compose.material3.ShapesKt#getLocalShapes",
    },
    {
      "wear-material3",
      "androidx.wear.compose.material3.ColorSchemeKt#getLocalColorScheme",
      "androidx.wear.compose.material3.TypographyKt#getLocalTypography",
      "androidx.wear.compose.material3.ShapesKt#getLocalShapes",
    },
    {
      "material",
      "androidx.compose.material.ColorsKt#getLocalColors",
      "androidx.compose.material.TypographyKt#getLocalTypography",
      "androidx.compose.material.ShapesKt#getLocalShapes",
    },
    {
      "wear-material",
      "androidx.wear.compose.material.ColorsKt#getLocalColors",
      "androidx.wear.compose.material.TypographyKt#getLocalTypography",
      "androidx.wear.compose.material.ShapesKt#getLocalShapes",
    },
  };

  /** Material 3's roles in the order its documentation lists them; any other follows by name. */
  static final List<String> ORDER =
      Arrays.asList(
          "primary",
          "onPrimary",
          "primaryContainer",
          "onPrimaryContainer",
          "inversePrimary",
          "primaryFixed",
          "primaryFixedDim",
          "onPrimaryFixed",
          "onPrimaryFixedVariant",
          "secondary",
          "onSecondary",
          "secondaryContainer",
          "onSecondaryContainer",
          "secondaryFixed",
          "secondaryFixedDim",
          "onSecondaryFixed",
          "onSecondaryFixedVariant",
          "tertiary",
          "onTertiary",
          "tertiaryContainer",
          "onTertiaryContainer",
          "tertiaryFixed",
          "tertiaryFixedDim",
          "onTertiaryFixed",
          "onTertiaryFixedVariant",
          "background",
          "onBackground",
          "surface",
          "onSurface",
          "surfaceVariant",
          "onSurfaceVariant",
          "surfaceTint",
          "inverseSurface",
          "inverseOnSurface",
          "error",
          "onError",
          "errorContainer",
          "onErrorContainer",
          "outline",
          "outlineVariant",
          "scrim",
          "surfaceBright",
          "surfaceDim",
          "surfaceContainer",
          "surfaceContainerHigh",
          "surfaceContainerHighest",
          "surfaceContainerLow",
          "surfaceContainerLowest",
          "displayLarge",
          "displayMedium",
          "displaySmall",
          "headlineLarge",
          "headlineMedium",
          "headlineSmall",
          "titleLarge",
          "titleMedium",
          "titleSmall",
          "bodyLarge",
          "bodyMedium",
          "bodySmall",
          "labelLarge",
          "labelMedium",
          "labelSmall",
          "extraSmall",
          "small",
          "medium",
          "large",
          "extraLarge");

  private ThemeReader() {}

  /** The windows on screen, as the framework's WindowManagerGlobal keeps them. */
  private static List<?> windows() throws ReflectiveOperationException {
    Class<?> global = Class.forName("android.view.WindowManagerGlobal");
    java.lang.reflect.Field views = global.getDeclaredField("mViews");
    views.setAccessible(true);
    return new ArrayList<>((List<?>) views.get(global.getMethod("getInstance").invoke(null)));
  }

  /** `ui theme`, on the main thread. */
  static String command(String[] args, Context context) throws ReflectiveOperationException {
    if (args.length > 2) return "error: usage: ui theme";
    List<View> roots = new ArrayList<>();
    for (Object view : windows()) roots.add((View) view);
    return snapshot(roots, context).toString();
  }

  /** The most used theme first; on the main thread. */
  static JSONObject snapshot(List<View> roots, Context context) {
    Walk walk = new Walk(context);
    for (View root : roots) walk.views(root);
    // Two token objects with the same values (a default scheme outside the theme, a theme
    // recreated by a recomposition) are one theme.
    Map<String, JSONObject> byTokens = new LinkedHashMap<>();
    for (Theme theme : walk.themes.values()) {
      JSONObject json = theme.json(walk);
      String key = theme.system + json.optJSONObject("resolvedTokens");
      JSONObject same = byTokens.get(key);
      if (same == null) {
        byTokens.put(key, json);
        continue;
      }
      try {
        same.put("nodes", same.getInt("nodes") + theme.nodes);
        JSONArray a = same.optJSONArray("bounds");
        if (a != null && theme.bounds != null) {
          Rect union = new Rect(a.getInt(0), a.getInt(1), a.getInt(2), a.getInt(3));
          union.union(theme.bounds);
          same.put("bounds", box(union));
        }
      } catch (org.json.JSONException e) {
        throw new IllegalStateException(e);
      }
    }
    List<JSONObject> sorted = new ArrayList<>(byTokens.values());
    sorted.sort(Comparator.comparingInt((JSONObject t) -> -t.optInt("nodes")));
    JSONArray themes = new JSONArray();
    for (JSONObject theme : sorted) themes.put(theme);
    JSONArray fonts = new JSONArray();
    List<Font> used = new ArrayList<>(walk.fonts.values());
    used.sort(
        Comparator.comparing((Font f) -> f.requested)
            .thenComparingInt(f -> f.weight)
            .thenComparing(f -> f.style)
            .thenComparing(f -> String.valueOf(f.sourceFile)));
    for (Font font : used) fonts.put(font.json());
    Json out =
        new Json()
            .put("themes", themes)
            .put("fonts", new Json().put("fonts", fonts).object());
    if (walk.truncated) out.put("truncated", true);
    return out.object();
  }

  /** One theme: the token objects a {@code MaterialTheme} provided, and the nodes under it. */
  private static final class Theme {
    final String system;
    final Object colors;
    final Object typography;
    final Object shapes;
    int nodes;
    Rect bounds;

    Theme(String system, Object colors, Object typography, Object shapes) {
      this.system = system;
      this.colors = colors;
      this.typography = typography;
      this.shapes = shapes;
    }

    JSONObject json(Walk walk) {
      Json tokens =
          new Json()
              .put("colorScheme", walk.colors(colors))
              .put("typography", walk.typography(typography))
              .put("shapes", walk.shapes(shapes));
      Json out =
          new Json()
              .put("system", system)
              .put("resolvedTokens", tokens.object())
              .put("consumers", new JSONArray())
              .put("nodes", nodes);
      if (bounds != null) out.put("bounds", box(bounds));
      return out.object();
    }
  }

  /** One font the text asked for, with where it was used. */
  private static final class Font {
    String requested;
    String resolved;
    int weight;
    String style;
    String sourceFile;
    int uses;
    final List<String> samples = new ArrayList<>();

    JSONObject json() {
      Json out =
          new Json()
              .put("requestedFamily", requested)
              .put("resolvedFamily", resolved)
              .put("weight", weight)
              .put("style", style)
              .put("consumerNodeIds", new JSONArray())
              .put("uses", uses)
              .put("samples", new JSONArray(samples));
      if (sourceFile != null) out.put("sourceFile", sourceFile);
      return out.object();
    }
  }

  private static final class Walk {
    final Context context;
    final Map<Class<?>, Map<String, Method>> methods = new HashMap<>();
    final Set<Object> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    /** By the identity of the three token objects. */
    final Map<List<Object>, Theme> themes = new LinkedHashMap<>();

    /** By the family itself (its faces, by value), weight and style. */
    final Map<List<Object>, Font> fonts = new LinkedHashMap<>();
    ClassLoader loader;
    /** Per system: its three {@code CompositionLocal}s, or null where the app has not got it. */
    List<Object[]> locals;

    Method localGet;
    Method boundsInWindow;
    Method toArgb;
    int visited;
    boolean truncated;
    int offsetX;
    int offsetY;

    Walk(Context context) {
      this.context = context;
    }

    void views(View view) {
      if (!view.isShown()) return;
      if (isComposeHost(view)) {
        Object root = call(view, "getRoot");
        if (root != null && seen.add(root)) {
          if (loader == null) start(view.getClass().getClassLoader());
          int[] at = new int[2];
          view.getLocationOnScreen(at);
          int[] inWindow = new int[2];
          view.getLocationInWindow(inWindow);
          offsetX = at[0] - inWindow[0];
          offsetY = at[1] - inWindow[1];
          node(root, 0);
        }
      }
      if (view instanceof ViewGroup) {
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount(); i++) views(group.getChildAt(i));
      }
    }

    void start(ClassLoader loader) {
      this.loader = loader;
      locals = new ArrayList<>();
      for (String[] system : SYSTEMS) {
        Object colors = local(system[1]);
        if (colors == null) continue;
        locals.add(system.length == 2 ? new Object[] {system[0], colors} : new Object[] {system[0], colors, local(system[2]), local(system[3])});
      }
      try {
        Class<?> map = Class.forName("androidx.compose.runtime.CompositionLocalMap", false, loader);
        Class<?> local = Class.forName("androidx.compose.runtime.CompositionLocal", false, loader);
        localGet = map.getMethod("get", local);
      } catch (ReflectiveOperationException | LinkageError e) {
        localGet = null;
      }
      try {
        Class<?> color = Class.forName("androidx.compose.ui.graphics.ColorKt", false, loader);
        for (Method m : color.getMethods()) {
          if (m.getName().startsWith("toArgb")
              && m.getParameterCount() == 1
              && m.getParameterTypes()[0] == long.class) {
            toArgb = m;
          }
        }
      } catch (ReflectiveOperationException | LinkageError e) {
        toArgb = null;
      }
    }

    /** A {@code CompositionLocal} from its file class's static getter ({@code Class#getter}). */
    Object local(String spec) {
      int hash = spec.indexOf('#');
      try {
        Class<?> c = Class.forName(spec.substring(0, hash), false, loader);
        String getter = spec.substring(hash + 1);
        for (Method m : c.getDeclaredMethods()) {
          // An internal property's getter keeps its name; tolerate a module suffix all the same.
          if (m.getParameterCount() == 0
              && (m.getName().equals(getter) || m.getName().startsWith(getter + "$"))) {
            m.setAccessible(true);
            return m.invoke(java.lang.reflect.Modifier.isStatic(m.getModifiers()) ? null : c.getField("INSTANCE").get(null));
          }
        }
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        // This system is not in the app.
      }
      return null;
    }

    void node(Object node, int depth) {
      if (++visited > MAX_NODES || depth > 400) {
        truncated = true;
        return;
      }
      Rect bounds = bounds(node);
      if (bounds != null) {
        theme(node, bounds);
        text(node);
      }
      for (Object child : children(node)) node(child, depth + 1);
    }

    /** A node's children: {@code LayoutNode}'s internal {@code children} list. */
    List<?> children(Object node) {
      Map<String, Method> byName = methods.computeIfAbsent(node.getClass(), k -> new HashMap<>());
      if (!byName.containsKey("~children")) {
        Method found = null;
        for (Method m : node.getClass().getMethods()) {
          if (m.getParameterCount() == 0 && List.class.isAssignableFrom(m.getReturnType())
              && (m.getName().startsWith("getChildren$") || m.getName().equals("getChildren"))) {
            found = m;
            break;
          }
        }
        byName.put("~children", found);
      }
      Method m = byName.get("~children");
      try {
        return m == null ? Collections.emptyList() : (List<?>) m.invoke(node);
      } catch (ReflectiveOperationException | RuntimeException e) {
        return Collections.emptyList();
      }
    }

    void theme(Object node, Rect bounds) {
      if (localGet == null || locals.isEmpty()) return;
      Object map = call(node, "getCompositionLocalMap");
      if (map == null) return;
      // A map that is a Map says which locals were provided: a local that was not answers its
      // default, so an app with two Material libraries would otherwise report the first's.
      Map<?, ?> provided = map instanceof Map ? (Map<?, ?>) map : null;
      for (Object[] system : locals) {
        if (provided != null && !provided.containsKey(system[1])) continue;
        Object held = get(map, system[1]);
        boolean one = system.length == 2;
        Object colors = one ? call(held, "getColorScheme") : held;
        if (colors == null) continue;
        Object typography = one ? call(held, "getTypography") : get(map, system[2]);
        Object shapes = one ? call(held, "getShapes") : get(map, system[3]);
        List<Object> key =
            Arrays.asList(new Identity(colors), new Identity(typography), new Identity(shapes));
        Theme theme =
            themes.computeIfAbsent(
                key, k -> new Theme((String) system[0], colors, typography, shapes));
        theme.nodes++;
        if (theme.bounds == null) theme.bounds = new Rect(bounds);
        else theme.bounds.union(bounds);
        // Without a map that says, the first system answering stands for the node.
        if (provided == null) return;
      }
    }

    Object get(Object map, Object local) {
      if (local == null) return null;
      try {
        return localGet.invoke(map, local);
      } catch (ReflectiveOperationException | RuntimeException e) {
        return null;
      }
    }

    /** A text layout's style, from the {@code Text…Element} among its modifiers, as a font. */
    void text(Object node) {
      Object infos = call(node, "getModifierInfo");
      if (!(infos instanceof List)) return;
      for (Object info : (List<?>) infos) {
        Object modifier = call(info, "getModifier");
        if (modifier == null) continue;
        String name = modifier.getClass().getSimpleName();
        if (!name.startsWith("Text") && !name.startsWith("SelectableText")) continue;
        if (!name.endsWith("Element")) continue;
        Object style = field(modifier, "style");
        if (style == null) continue;
        Object resolver = field(modifier, "fontFamilyResolver");
        Object text = field(modifier, "text");
        String string = text == null ? "" : text.toString();
        Object family = getter(style, "getFontFamily");
        Object fontWeight = getter(style, "getFontWeight");
        Object fontStyle = getter(style, "getFontStyle");
        // An AnnotatedString's spans may set their own family, weight or style. As Compose does,
        // the text is split where a span starts or ends, and each piece takes the base style
        // overridden by every span over it, in order; each font is counted once per text.
        List<Object[]> fontSpans = new ArrayList<>();
        java.util.TreeSet<Integer> cuts = new java.util.TreeSet<>();
        cuts.add(0);
        cuts.add(string.length());
        Object spans = text == null ? null : call(text, "getSpanStyles");
        if (spans instanceof List) {
          for (Object range : (List<?>) spans) {
            Object span = call(range, "getItem");
            Object f = getter(span, "getFontFamily");
            Object w = getter(span, "getFontWeight");
            Object st = getter(span, "getFontStyle");
            if (f == null && w == null && st == null) continue;
            int start = clamp(call(range, "getStart"), string.length());
            int end = clamp(call(range, "getEnd"), string.length());
            if (end <= start) continue;
            fontSpans.add(new Object[] {start, end, f, w, st});
            cuts.add(start);
            cuts.add(end);
          }
        }
        Map<List<Object>, String> seen = new LinkedHashMap<>();
        Map<List<Object>, Object[]> faces = new LinkedHashMap<>();
        Integer from = null;
        for (int cut : cuts) {
          if (from != null && cut > from) {
            Object[] face = {family, fontWeight, fontStyle};
            for (Object[] span : fontSpans) {
              if ((Integer) span[0] > from || (Integer) span[1] < cut) continue;
              for (int k = 0; k < 3; k++) if (span[k + 2] != null) face[k] = span[k + 2];
            }
            List<Object> key = Arrays.asList(face);
            String piece = string.substring(from, cut);
            if (!seen.containsKey(key)) {
              seen.put(key, piece);
              faces.put(key, face);
            } else if (seen.get(key).trim().isEmpty()) {
              seen.put(key, piece);
            }
          }
          from = cut;
        }
        if (faces.isEmpty()) {
          font(family, fontWeight, fontStyle, resolver, "");
        }
        for (Map.Entry<List<Object>, Object[]> e : faces.entrySet()) {
          Object[] face = e.getValue();
          font(face[0], face[1], face[2], resolver, sample(seen.get(e.getKey())));
        }
        return;
      }
    }

    int clamp(Object value, int length) {
      int v = value instanceof Integer ? (Integer) value : 0;
      return Math.max(0, Math.min(length, v));
    }

    String sample(String text) {
      String s = text.replace('\n', ' ').trim();
      return s.length() > 40 ? s.substring(0, 40) + "…" : s;
    }

    void font(Object family, Object fontWeight, Object fontStyle, Object resolver, String sample) {
      int weight = 400;
      Object w = fontWeight == null ? null : call(fontWeight, "getWeight");
      if (w instanceof Integer) weight = (Integer) w;
      String italic = fontStyle != null && fontStyle.toString().contains("Italic") ? "italic" : "normal";
      String requested = requestedFamily(family);
      // The family itself, not its label: two families can share a first face and differ after.
      List<Object> key = Arrays.asList(family == null ? "" : family, weight, italic);
      Font font = fonts.get(key);
      if (font == null) {
        font = new Font();
        font.requested = requested;
        font.weight = weight;
        font.style = italic;
        Object matched = matching(family, weight, italic);
        font.resolved = resolve(resolver, family, fontWeight, fontStyle, matched, requested);
        font.sourceFile = sourceFile(matched);
        fonts.put(key, font);
      }
      font.uses++;
      if (sample != null && !sample.isEmpty()
          && font.samples.size() < MAX_SAMPLES
          && !font.samples.contains(sample)) {
        font.samples.add(sample);
      }
    }

    /** What to call it: the default, a generic family's name, or a list's first face. */
    String requestedFamily(Object family) {
      if (family == null) return "FontFamily.Default";
      List<?> fonts = fontList(family);
      if (!fonts.isEmpty()) return label(fonts.get(0));
      Object name = call(family, "getName");
      return name instanceof String ? (String) name : family.toString();
    }

    List<?> fontList(Object family) {
      if (family == null || !family.getClass().getSimpleName().equals("FontListFontFamily")) {
        return Collections.emptyList();
      }
      Object fonts = call(family, "getFonts");
      return fonts instanceof List ? (List<?>) fonts : Collections.emptyList();
    }

    Object matching(Object family, int weight, String style) {
      List<?> fonts = fontList(family);
      if (fonts.isEmpty()) return null;
      int[] weights = new int[fonts.size()];
      boolean[] italic = new boolean[fonts.size()];
      for (int i = 0; i < weights.length; i++) {
        Object w = call(call(fonts.get(i), "getWeight"), "getWeight");
        weights[i] = w instanceof Integer ? (Integer) w : 400;
        italic[i] = fontStyle(fonts.get(i)).equals("italic");
      }
      int at = match(weights, italic, weight, style.equals("italic"));
      return at < 0 ? null : fonts.get(at);
    }

    String fontStyle(Object font) {
      Object s = getter(font, "getStyle");
      return s != null && (s.toString().contains("Italic") || s.toString().equals("1")) ? "italic" : "normal";
    }

    /** A font's identity: a downloadable font's, a file's path, or its resource. */
    String label(Object font) {
      Object identity = field(font, "identity");
      if (identity instanceof String && !((String) identity).isEmpty()) return (String) identity;
      Object file = getter(font, "getFile");
      if (file instanceof java.io.File) return ((java.io.File) file).getName();
      Integer res = resId(font);
      if (res != null) {
        try {
          return "R.font." + context.getResources().getResourceEntryName(res);
        } catch (RuntimeException e) {
          return "res/font/" + res;
        }
      }
      return font.toString();
    }

    Integer resId(Object font) {
      Object id = field(font, "resId");
      return id instanceof Integer ? (Integer) id : null;
    }

    String sourceFile(Object font) {
      if (font == null) return null;
      Integer res = resId(font);
      if (res == null) {
        Object file = getter(font, "getFile");
        return file instanceof java.io.File ? ((java.io.File) file).getPath() : null;
      }
      try {
        TypedValue value = new TypedValue();
        context.getResources().getValue(res, value, true);
        return value.string == null ? null : value.string.toString();
      } catch (RuntimeException e) {
        return null;
      }
    }

    /**
     * The family the resolver gave the text: the face's own name where the platform keeps one
     * ({@code Typeface#getSystemFontFamilyName}), else the matched face's, else the request's.
     */
    String resolve(
        Object resolver,
        Object family,
        Object fontWeight,
        Object fontStyle,
        Object matched,
        String requested) {
      Object typeface = null;
      if (resolver != null && fontWeight != null) {
        for (Method m : resolver.getClass().getMethods()) {
          if (!m.getName().startsWith("resolve") || m.getParameterCount() != 4) continue;
          try {
            m.setAccessible(true);
            Object state =
                m.invoke(
                    resolver,
                    family,
                    fontWeight,
                    fontStyle == null ? 0 : unbox(fontStyle),
                    0xFFFF);
            typeface = call(state, "getValue");
          } catch (ReflectiveOperationException | RuntimeException e) {
            typeface = null;
          }
          break;
        }
      }
      if (typeface instanceof android.graphics.Typeface) {
        Object name = call(typeface, "getSystemFontFamilyName");
        if (name instanceof String && !((String) name).isEmpty()) return (String) name;
      }
      if (matched != null) return label(matched);
      return family == null ? "sans-serif" : requested;
    }

    int unbox(Object valueClass) {
      Object v = call(valueClass, "unbox-impl");
      if (v instanceof Integer) return (Integer) v;
      return 0;
    }

    JSONObject colors(Object scheme) {
      Json out = new Json();
      if (scheme == null) return out.object();
      Map<String, Object> raw = new HashMap<>();
      for (Method m : scheme.getClass().getMethods()) {
        if (m.getParameterCount() != 0 || m.getReturnType() != long.class) continue;
        String name = property(m.getName());
        if (name == null) continue;
        try {
          long packed = (Long) m.invoke(scheme);
          raw.put(name, hexArgb(packed));
        } catch (ReflectiveOperationException | RuntimeException e) {
          // Not a color.
        }
      }
      for (String name : ordered(raw.keySet())) out.put(name, raw.get(name));
      return out.object();
    }

    JSONObject typography(Object typography) {
      Json out = new Json();
      if (typography == null) return out.object();
      Map<String, Object> raw = new HashMap<>();
      for (Method m : typography.getClass().getMethods()) {
        if (m.getParameterCount() != 0
            || !m.getReturnType().getName().equals("androidx.compose.ui.text.TextStyle")) {
          continue;
        }
        String name = property(m.getName());
        if (name == null) continue;
        try {
          raw.put(name, token(m.invoke(typography)));
        } catch (ReflectiveOperationException | RuntimeException e) {
          // Not readable.
        }
      }
      for (String name : ordered(raw.keySet())) out.put(name, raw.get(name));
      return out.object();
    }

    JSONObject shapes(Object shapes) {
      Json out = new Json();
      if (shapes == null) return out.object();
      Map<String, Object> raw = new HashMap<>();
      for (Method m : shapes.getClass().getMethods()) {
        if (m.getParameterCount() != 0 || m.getReturnType().isPrimitive()) continue;
        String name = property(m.getName());
        if (name == null) continue;
        try {
          Object value = m.invoke(shapes);
          if (value != null && value.getClass().getName().contains("Shape")) {
            raw.put(name, value.toString());
          }
        } catch (ReflectiveOperationException | RuntimeException e) {
          // Not readable.
        }
      }
      for (String name : ordered(raw.keySet())) out.put(name, raw.get(name));
      return out.object();
    }

    /** A type role: the style's family, size, weight, style, line height, spacing. */
    JSONObject token(Object style) {
      Json out = new Json();
      Object family = getter(style, "getFontFamily");
      if (family != null) out.put("fontFamily", family.toString());
      unit(out, "fontSize", getter(style, "getFontSize"));
      Object weight = getter(style, "getFontWeight");
      if (weight != null) out.put("fontWeight", weight.toString());
      Object fontStyle = getter(style, "getFontStyle");
      if (fontStyle != null) out.put("fontStyle", fontStyle.toString());
      unit(out, "lineHeight", getter(style, "getLineHeight"));
      unit(out, "letterSpacing", getter(style, "getLetterSpacing"));
      return out.object();
    }

    /** A packed {@code TextUnit}: its value, and Sp or Em; nothing when unspecified. */
    void unit(Json out, String name, Object packed) {
      if (!(packed instanceof Long)) return;
      long[] unit = textUnit((Long) packed);
      if (unit == null) return;
      // Through its shortest decimal, so -0.2f reads -0.2 and not -0.20000000298.
      out.put(name, Double.parseDouble(Float.toString(Float.intBitsToFloat((int) unit[0]))));
      out.put(name + "Unit", unit[1] == 1 ? "Sp" : "Em");
    }

    String hexArgb(long packed) {
      int argb;
      try {
        argb = toArgb != null ? (Integer) toArgb.invoke(null, packed) : (int) (packed >>> 32);
      } catch (ReflectiveOperationException | RuntimeException e) {
        argb = (int) (packed >>> 32);
      }
      return String.format("#%08X", argb);
    }

    /** A value-class property's getter ({@code getPrimary-0d7_KjU}), called by its plain name. */
    Object getter(Object target, String name) {
      if (target == null) return null;
      Map<String, Method> byName = methods.computeIfAbsent(target.getClass(), k -> new HashMap<>());
      String key = "~" + name;
      Method method = byName.get(key);
      if (method == null && !byName.containsKey(key)) {
        for (Method m : target.getClass().getMethods()) {
          if (m.getParameterCount() == 0
              && unmangled(m.getName()).equals(name)) {
            method = m;
            m.setAccessible(true);
            break;
          }
        }
        byName.put(key, method);
      }
      if (method == null) return null;
      try {
        return method.invoke(target);
      } catch (ReflectiveOperationException | RuntimeException e) {
        return null;
      }
    }

    Rect bounds(Object node) {
      if (!Boolean.TRUE.equals(call(node, "isPlaced"))) return null;
      Object coordinates = call(node, "getCoordinates");
      if (coordinates == null || !Boolean.TRUE.equals(call(coordinates, "isAttached"))) return null;
      try {
        if (boundsInWindow == null) {
          boundsInWindow =
              Class.forName("androidx.compose.ui.layout.LayoutCoordinatesKt", false, loader)
                  .getMethod(
                      "boundsInWindow",
                      Class.forName("androidx.compose.ui.layout.LayoutCoordinates", false, loader));
        }
        Object rect = boundsInWindow.invoke(null, coordinates);
        Rect r =
            new Rect(
                offsetX + Math.round((Float) call(rect, "getLeft")),
                offsetY + Math.round((Float) call(rect, "getTop")),
                offsetX + Math.round((Float) call(rect, "getRight")),
                offsetY + Math.round((Float) call(rect, "getBottom")));
        return r.isEmpty() ? null : r;
      } catch (ReflectiveOperationException | RuntimeException | LinkageError e) {
        return null;
      }
    }

    boolean isComposeHost(View view) {
      for (Class<?> c = view.getClass(); c != null && c != View.class; c = c.getSuperclass()) {
        if (c.getName().equals("androidx.compose.ui.platform.AndroidComposeView")) return true;
      }
      return false;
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

  /** Identity, for a map key: two themes are one when they share the same token objects. */
  private static final class Identity {
    final Object value;

    Identity(Object value) {
      this.value = value;
    }

    @Override
    public boolean equals(Object o) {
      return o instanceof Identity && ((Identity) o).value == value;
    }

    @Override
    public int hashCode() {
      return System.identityHashCode(value);
    }
  }

  /** A getter's property name ({@code getOnPrimary-0d7_KjU} is onPrimary); null for others. */
  static String property(String method) {
    if (!method.startsWith("get") || method.length() < 4) return null;
    String name = method.substring(3);
    name = unmangled(name);
    int dollar = name.indexOf('$');
    if (dollar >= 0) return null;
    if (name.isEmpty() || name.equals("Class")) return null;
    return Character.toLowerCase(name.charAt(0)) + name.substring(1);
  }

  /**
   * `name` without the suffix Kotlin gives a function taking or returning a value class: {@code
   * -0d7_KjU}, or {@code _0d7_KjU} where a dex tool has rewritten the dash.
   */
  static String unmangled(String name) {
    int dash = name.indexOf('-');
    if (dash >= 0) return name.substring(0, dash);
    if (name.length() > 8 && name.charAt(name.length() - 8) == '_') {
      String suffix = name.substring(name.length() - 7);
      if (suffix.matches("[A-Za-z0-9_]{7}") && !suffix.equals(suffix.toLowerCase())) {
        return name.substring(0, name.length() - 8);
      }
    }
    return name;
  }

  /**
   * The face Compose's {@code FontMatcher} picks (CSS's font matching): the exact weight and style;
   * else among the faces of the style (all, where none is), below 400 the nearest lighter, above
   * 500 the nearest heavier, and between, the nearest up to 500 before the rest. -1 for no faces.
   */
  static int match(int[] weights, boolean[] italic, int weight, boolean wantItalic) {
    for (int i = 0; i < weights.length; i++) {
      if (weights[i] == weight && italic[i] == wantItalic) return i;
    }
    boolean anyStyle = false;
    for (boolean b : italic) anyStyle |= b == wantItalic;
    int below = -1;
    int above = -1;
    int belowTo500 = -1;
    int aboveTo500 = -1;
    for (int i = 0; i < weights.length; i++) {
      if (anyStyle && italic[i] != wantItalic) continue;
      int w = weights[i];
      if (w == weight) return i;
      if (w < weight && (below < 0 || w > weights[below])) below = i;
      if (w > weight && (above < 0 || w < weights[above])) above = i;
      if (w <= 500) {
        if (w < weight && (belowTo500 < 0 || w > weights[belowTo500])) belowTo500 = i;
        if (w > weight && (aboveTo500 < 0 || w < weights[aboveTo500])) aboveTo500 = i;
      }
    }
    if (weight < 400) return below >= 0 ? below : above;
    if (weight > 500) return above >= 0 ? above : below;
    if (aboveTo500 >= 0) return aboveTo500;
    if (belowTo500 >= 0) return belowTo500;
    return above;
  }

  /** `names` in Material's order, then the rest by name. */
  static List<String> ordered(Set<String> names) {
    List<String> out = new ArrayList<>(names);
    out.sort(
        Comparator.comparingInt(
                (String n) -> ORDER.indexOf(n) < 0 ? Integer.MAX_VALUE : ORDER.indexOf(n))
            .thenComparing(n -> n));
    return out;
  }

  /**
   * A packed {@code TextUnit}: {value bits, 1 for Sp or 2 for Em}; null when unspecified. The type
   * is in bits 32–39 ({@code 0x1_0000_0000} Sp, {@code 0x2_0000_0000} Em), the float in the rest.
   */
  static long[] textUnit(long packed) {
    long type = (packed >>> 32) & 0xFF;
    if (type != 1 && type != 2) return null;
    return new long[] {packed & 0xFFFFFFFFL, type};
  }

  /** A field of the object's class or a superclass, by name; null where there is none. */
  private static Object field(Object target, String name) {
    for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
      try {
        java.lang.reflect.Field f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f.get(target);
      } catch (NoSuchFieldException e) {
        // up a class
      } catch (ReflectiveOperationException | RuntimeException e) {
        return null;
      }
    }
    return null;
  }

  /** A JSONObject whose put throws nothing checked and keeps a null as null. */
  private static final class Json {
    private final JSONObject object = new JSONObject();

    Json put(String key, Object value) {
      try {
        object.put(key, value == null ? JSONObject.NULL : value);
      } catch (org.json.JSONException e) {
        throw new IllegalStateException(e);
      }
      return this;
    }

    JSONObject object() {
      return object;
    }
  }

  private static JSONArray box(Rect r) {
    return new JSONArray().put(r.left).put(r.top).put(r.right).put(r.bottom);
  }
}
