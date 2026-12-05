package ee.schimke.composeai.simulator.hook;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Registry of load-time ASM method hooks whose return overrides and logging can be toggled live
 * over the control channel ({@code hooks} command).
 *
 * <p>Kept out of the Robolectric sandbox ({@code doNotAcquirePackage}) so {@code
 * SimulatorSandboxClassLoader} and the in-sandbox {@code Session} share one registry. Zero
 * overhead when no hooks are configured.
 */
public final class MethodHookRegistry {

  /**
   * System property holding either a JSON hook config string (array or object), a path to a JSON
   * file, or semicolon-separated inline specs ({@code com.example.Flags#isEnabled=true}).
   */
  public static final String HOOKS_PROPERTY = "composeai.simulator.hooks";

  private static final int MAX_LOG = 500;

  private static final Map<String, HookRule> byId = new ConcurrentHashMap<>();
  private static final Map<String, List<HookRule>> byClass = new ConcurrentHashMap<>();
  private static final Set<String> hookedClassResources = ConcurrentHashMap.newKeySet();
  private static final ArrayDeque<CallTrace> traces = new ArrayDeque<>();
  private static final AtomicInteger nextId = new AtomicInteger();
  private static final AtomicLong traceIds = new AtomicLong();

  private static volatile boolean loadedFromProperty;

  private MethodHookRegistry() {}

  /** Loads hooks from {@value #HOOKS_PROPERTY} once (idempotent). */
  public static synchronized void loadFromProperty() {
    if (loadedFromProperty) return;
    loadedFromProperty = true;
    String raw = System.getProperty(HOOKS_PROPERTY);
    if (raw == null || raw.isBlank()) return;
    loadSpec(raw.trim());
  }

  /** Parses and registers hooks from a JSON string, a file path, or inline {@code class#method=val} specs. */
  public static void loadSpec(String raw) {
    if (raw == null || raw.isBlank()) return;
    String trimmed = raw.trim();
    if (!trimmed.startsWith("[") && !trimmed.startsWith("{")) {
      Path path = Path.of(trimmed);
      if (Files.isRegularFile(path)) {
        try {
          trimmed = Files.readString(path).trim();
        } catch (IOException e) {
          System.err.println("android-simulator: failed to read hook config " + path + ": " + e);
          return;
        }
      }
    }
    if (trimmed.startsWith("[")) {
      try {
        JSONArray arr = new JSONArray(trimmed);
        for (int i = 0; i < arr.length(); i++) {
          register(arr.getJSONObject(i));
        }
      } catch (JSONException e) {
        System.err.println("android-simulator: invalid JSON hook array: " + e);
      }
      return;
    }
    if (trimmed.startsWith("{")) {
      try {
        JSONObject obj = new JSONObject(trimmed);
        if (obj.has("hooks") && obj.optJSONArray("hooks") != null) {
          JSONArray arr = obj.getJSONArray("hooks");
          for (int i = 0; i < arr.length(); i++) {
            register(arr.getJSONObject(i));
          }
        } else {
          register(obj);
        }
      } catch (JSONException e) {
        System.err.println("android-simulator: invalid JSON hook object: " + e);
      }
      return;
    }
    // Semicolon-separated inline specs: com.example.Flags#isBeta=true;com.example.A#b
    for (String entry : trimmed.split(";")) {
      String part = entry.trim();
      if (part.isEmpty()) continue;
      registerInline(part);
    }
  }

  /** Parses {@code className#methodName[(descriptor)][=value]} into a {@link HookRule}. */
  public static HookRule registerInline(String spec) {
    int hash = spec.indexOf('#');
    if (hash <= 0 || hash >= spec.length() - 1) {
      throw new IllegalArgumentException(
          "hook spec must be className#methodName[=value], got: " + spec);
    }
    String className = spec.substring(0, hash).trim();
    String rest = spec.substring(hash + 1).trim();
    int eq = rest.indexOf('=');
    String methodPart = eq >= 0 ? rest.substring(0, eq).trim() : rest;
    boolean hasOverride = eq >= 0;
    Object overrideVal = hasOverride ? parseScalar(rest.substring(eq + 1).trim()) : null;

    String methodName = methodPart;
    String descriptor = null;
    int paren = methodPart.indexOf('(');
    if (paren > 0) {
      methodName = methodPart.substring(0, paren).trim();
      descriptor = methodPart.substring(paren).trim();
    }
    return register(
        new HookRule(
            "hook-" + nextId.incrementAndGet(),
            className,
            methodName,
            descriptor,
            true,
            hasOverride,
            overrideVal,
            true));
  }

  public static HookRule register(JSONObject spec) {
    String id = spec.optString("id", "").trim();
    if (id.isEmpty()) id = "hook-" + nextId.incrementAndGet();
    String className = spec.optString("class", spec.optString("className", "")).trim();
    String methodName = spec.optString("method", spec.optString("methodName", "*")).trim();
    String descriptor = spec.optString("descriptor", "").trim();
    if (className.isEmpty()) throw new IllegalArgumentException("hook requires 'class'");
    if (methodName.isEmpty()) methodName = "*";
    boolean enabled = spec.optBoolean("enabled", true);
    boolean hasOverride = spec.has("value");
    Object value = hasOverride ? unwrapJsonValue(spec.opt("value")) : null;
    boolean log = spec.optBoolean("log", !hasOverride);
    return register(
        new HookRule(
            id,
            className,
            methodName,
            descriptor.isEmpty() ? null : descriptor,
            enabled,
            hasOverride,
            value,
            log));
  }

  public static HookRule register(HookRule rule) {
    byId.put(rule.id, rule);
    byClass.computeIfAbsent(rule.internalClassName, k -> new CopyOnWriteArrayList<>()).add(rule);
    hookedClassResources.add(rule.internalClassName + ".class");
    return rule;
  }

  public static void reset() {
    byId.clear();
    byClass.clear();
    hookedClassResources.clear();
    synchronized (traces) {
      traces.clear();
    }
    nextId.set(0);
    traceIds.set(0);
    loadedFromProperty = false;
  }

  /** Fast O(1) check called by {@code SimulatorSandboxClassLoader} for every class load. */
  public static boolean wants(String classResName) {
    if (!loadedFromProperty) loadFromProperty();
    return !hookedClassResources.isEmpty() && hookedClassResources.contains(classResName);
  }

  public static List<HookRule> rulesForClass(String internalClassName) {
    List<HookRule> list = byClass.get(internalClassName);
    return list == null ? Collections.emptyList() : list;
  }

  /**
   * Entry point invoked by ASM-instrumented methods. Must remain {@code public static} with this
   * exact signature.
   */
  public static HookDecision beforeCall(String hookId, Object target, Object[] args) {
    HookRule rule = byId.get(hookId);
    if (rule == null || !rule.enabled) {
      return HookDecision.PROCEED;
    }
    rule.hits.incrementAndGet();
    boolean override = rule.hasOverride;
    Object val = rule.overrideValue;
    if (rule.log) {
      recordTrace(rule, args, override, val);
    }
    return override ? new HookDecision(true, val) : HookDecision.PROCEED;
  }

  private static void recordTrace(HookRule rule, Object[] args, boolean overridden, Object val) {
    List<String> argStrings = new ArrayList<>(args == null ? 0 : args.length);
    if (args != null) {
      for (Object a : args) {
        argStrings.add(a == null ? "null" : String.valueOf(a));
      }
    }
    CallTrace trace =
        new CallTrace(
            traceIds.incrementAndGet(),
            System.currentTimeMillis(),
            rule.id,
            rule.className,
            rule.methodName,
            argStrings,
            overridden,
            overridden ? String.valueOf(val) : null);
    synchronized (traces) {
      traces.addLast(trace);
      while (traces.size() > MAX_LOG) traces.removeFirst();
    }
  }

  public static List<CallTrace> traces() {
    synchronized (traces) {
      return new ArrayList<>(traces);
    }
  }

  public static void clearTraces() {
    synchronized (traces) {
      traces.clear();
    }
  }

  /** Handles the {@code hooks} control-channel command. */
  public static JSONObject command(JSONObject c) throws JSONException {
    if (!loadedFromProperty) loadFromProperty();
    String op = c.optString("op", "list").trim();
    switch (op) {
      case "list":
      case "status":
        return statusJson();
      case "set":
        {
          String id = c.getString("id");
          HookRule rule = byId.get(id);
          if (rule == null) throw new IllegalArgumentException("unknown hook id: " + id);
          if (c.has("enabled")) rule.enabled = c.getBoolean("enabled");
          if (c.has("log")) rule.log = c.getBoolean("log");
          if (c.optBoolean("clearOverride", false)) {
            rule.hasOverride = false;
            rule.overrideValue = null;
          } else if (c.has("value")) {
            rule.hasOverride = true;
            rule.overrideValue = unwrapJsonValue(c.opt("value"));
          }
          JSONObject out = statusJson();
          out.put("hook", rule.toJson());
          return out;
        }
      case "add":
        {
          // Note: classes already loaded will not be re-instrumented; takes effect for classes
          // loaded after this call (or on next launch via --hook).
          HookRule rule = register(c);
          JSONObject out = statusJson();
          out.put("hook", rule.toJson());
          return out;
        }
      case "log":
        {
          int limit = c.optInt("limit", 50);
          List<CallTrace> all = traces();
          JSONArray arr = new JSONArray();
          for (int i = Math.max(0, all.size() - limit); i < all.size(); i++) {
            arr.put(all.get(i).toJson());
          }
          JSONObject out = new JSONObject();
          out.put("traces", arr);
          out.put("total", all.size());
          return out;
        }
      case "clearLog":
        clearTraces();
        return new JSONObject().put("cleared", true);
      default:
        throw new IllegalArgumentException(
            "unknown hooks op: " + op + " (expected list|set|add|log|clearLog)");
    }
  }

  public static JSONObject statusJson() throws JSONException {
    JSONArray arr = new JSONArray();
    for (HookRule r : byId.values()) arr.put(r.toJson());
    JSONObject out = new JSONObject();
    out.put("hooks", arr);
    out.put("traces", traces().size());
    return out;
  }

  private static Object parseScalar(String raw) {
    if ("null".equals(raw)) return null;
    if ("true".equalsIgnoreCase(raw)) return Boolean.TRUE;
    if ("false".equalsIgnoreCase(raw)) return Boolean.FALSE;
    try {
      if (raw.endsWith("L") || raw.endsWith("l")) {
        return Long.parseLong(raw.substring(0, raw.length() - 1));
      }
      if (raw.contains(".")) return Double.parseDouble(raw);
      return Integer.parseInt(raw);
    } catch (NumberFormatException ignored) {
      return raw;
    }
  }

  private static Object unwrapJsonValue(Object v) {
    return v == JSONObject.NULL ? null : v;
  }

  public static final class HookDecision {
    public static final HookDecision PROCEED = new HookDecision(false, null);

    public final boolean shouldReturn;
    public final Object value;

    public HookDecision(boolean shouldReturn, Object value) {
      this.shouldReturn = shouldReturn;
      this.value = value;
    }
  }

  public static final class HookRule {
    public final String id;
    public final String className;
    public final String internalClassName;
    public final String methodName;
    public final String descriptor;
    public volatile boolean enabled;
    public volatile boolean hasOverride;
    public volatile Object overrideValue;
    public volatile boolean log;
    public volatile boolean instrumented;
    public final AtomicLong hits = new AtomicLong();

    public HookRule(
        String id,
        String className,
        String methodName,
        String descriptor,
        boolean enabled,
        boolean hasOverride,
        Object overrideValue,
        boolean log) {
      this.id = id;
      this.className = className.replace('/', '.');
      this.internalClassName = className.replace('.', '/');
      this.methodName = methodName;
      this.descriptor = descriptor;
      this.enabled = enabled;
      this.hasOverride = hasOverride;
      this.overrideValue = overrideValue;
      this.log = log;
    }

    public boolean matchesMethod(String name, String desc) {
      if (!"*".equals(methodName) && !methodName.equals(name)) return false;
      return descriptor == null || descriptor.equals(desc);
    }

    public JSONObject toJson() throws JSONException {
      JSONObject o = new JSONObject();
      o.put("id", id);
      o.put("class", className);
      o.put("method", methodName);
      if (descriptor != null) o.put("descriptor", descriptor);
      o.put("enabled", enabled);
      o.put("hasOverride", hasOverride);
      if (hasOverride) o.put("value", overrideValue == null ? JSONObject.NULL : overrideValue);
      o.put("log", log);
      o.put("instrumented", instrumented);
      o.put("hits", hits.get());
      return o;
    }
  }

  public record CallTrace(
      long id,
      long timestampMs,
      String hookId,
      String className,
      String methodName,
      List<String> args,
      boolean overridden,
      String returned) {

    public JSONObject toJson() throws JSONException {
      JSONObject o = new JSONObject();
      o.put("id", id);
      o.put("timestampMs", timestampMs);
      o.put("hookId", hookId);
      o.put("class", className);
      o.put("method", methodName);
      o.put("args", new JSONArray(args));
      o.put("overridden", overridden);
      if (overridden) o.put("returned", returned == null ? JSONObject.NULL : returned);
      return o;
    }
  }
}
