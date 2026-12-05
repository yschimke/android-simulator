package ee.schimke.composeai.simulator.gms.phenotype;

import android.app.Application;
import android.content.Intent;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Simulated Google Play services Phenotype / Mendel flag override store.
 *
 * <p>Holds per-package (and wildcard {@code "*"}) flag overrides served via {@link
 * PhenotypeContentProvider} ({@code content://com.google.android.gms.phenotype/<package>}) and
 * {@link ee.schimke.composeai.simulator.shadows.gms.ShadowPhenotypeFlag}, and records every
 * package and flag key the app queries so callers can discover hidden flags via {@code phenotype
 * observed}.
 */
public final class GmsPhenotype {

  public static final String AUTHORITY = "com.google.android.gms.phenotype";
  public static final String ACTION_UPDATE = "com.google.android.gms.phenotype.UPDATE";
  public static final String EXTRA_PACKAGE_NAME = "com.google.android.gms.phenotype.PACKAGE_NAME";
  public static final String WILDCARD_PACKAGE = "*";

  private static volatile GmsPhenotype current;

  private final Application app;
  // packageName (or "*") -> (flagKey -> value)
  private final Map<String, Map<String, Object>> overrides = new ConcurrentHashMap<>();
  // packageName -> observed flag keys queried by the app
  private final Map<String, Set<String>> observed = new ConcurrentHashMap<>();

  public GmsPhenotype(Application app) {
    this.app = app;
  }

  public static synchronized GmsPhenotype install(Application app) {
    GmsPhenotype existing = current;
    if (existing != null && existing.app == app) return existing;
    GmsPhenotype created = new GmsPhenotype(app);
    current = created;
    org.robolectric.shadows.ShadowContentResolver.registerProviderInternal(
        AUTHORITY, new PhenotypeContentProvider(created));
    return created;
  }

  public static GmsPhenotype current() {
    return current;
  }

  public static synchronized void resetGlobal() {
    current = null;
  }

  public void setFlag(String pkg, String key, Object value) {
    String p = normalizePackage(pkg);
    if (value == null || value == JSONObject.NULL) {
      Map<String, Object> m = overrides.get(p);
      if (m != null) m.remove(key);
      return;
    }
    overrides.computeIfAbsent(p, k -> new ConcurrentHashMap<>()).put(key, value);
  }

  public void removeFlag(String pkg, String key) {
    String p = normalizePackage(pkg);
    Map<String, Object> m = overrides.get(p);
    if (m != null) m.remove(key);
  }

  public void clear() {
    overrides.clear();
  }

  public void recordObserved(String pkg, String key) {
    String p = normalizePackage(pkg);
    Set<String> set = observed.computeIfAbsent(p, k -> ConcurrentHashMap.newKeySet());
    if (key != null && !key.isEmpty()) set.add(key);
  }

  /** Effective flags for {@code pkg}: wildcard {@code "*"} entries merged with package-specific ones. */
  public Map<String, Object> flagsForPackage(String pkg) {
    Map<String, Object> merged = new LinkedHashMap<>();
    Map<String, Object> wild = overrides.get(WILDCARD_PACKAGE);
    if (wild != null) merged.putAll(wild);
    if (pkg != null && !pkg.isEmpty() && !WILDCARD_PACKAGE.equals(pkg)) {
      Map<String, Object> exact = overrides.get(pkg);
      if (exact != null) merged.putAll(exact);
    }
    return Collections.unmodifiableMap(merged);
  }

  public Object lookup(String pkg, String key) {
    recordObserved(pkg, key);
    if (pkg != null && !pkg.isEmpty()) {
      Map<String, Object> exact = overrides.get(pkg);
      if (exact != null && exact.containsKey(key)) return exact.get(key);
    }
    Map<String, Object> wild = overrides.get(WILDCARD_PACKAGE);
    return wild == null ? null : wild.get(key);
  }

  public boolean hasOverride(String pkg, String key) {
    if (pkg != null && !pkg.isEmpty()) {
      Map<String, Object> exact = overrides.get(pkg);
      if (exact != null && exact.containsKey(key)) return true;
    }
    Map<String, Object> wild = overrides.get(WILDCARD_PACKAGE);
    return wild != null && wild.containsKey(key);
  }

  public void sendUpdateBroadcast(String pkg) {
    if (app == null) return;
    Intent intent = new Intent(ACTION_UPDATE);
    if (pkg != null && !pkg.isEmpty() && !WILDCARD_PACKAGE.equals(pkg)) {
      intent.putExtra(EXTRA_PACKAGE_NAME, pkg);
    }
    intent.setPackage(app.getPackageName());
    app.sendBroadcast(intent);
  }

  public JSONObject command(JSONObject c) throws JSONException {
    String op = c.optString("op", "status").trim();
    switch (op) {
      case "status":
      case "list":
        return describe();
      case "set":
        {
          String pkg = c.optString("package", WILDCARD_PACKAGE);
          if (c.has("flags") && c.optJSONObject("flags") != null) {
            JSONObject flags = c.getJSONObject("flags");
            Iterator<String> keys = flags.keys();
            while (keys.hasNext()) {
              String k = keys.next();
              setFlag(pkg, k, flags.opt(k));
            }
          } else {
            String key = c.getString("key");
            setFlag(pkg, key, c.opt("value"));
          }
          if (c.optBoolean("broadcast", true)) {
            sendUpdateBroadcast(pkg);
          }
          return describe();
        }
      case "remove":
        {
          String pkg = c.optString("package", WILDCARD_PACKAGE);
          removeFlag(pkg, c.getString("key"));
          if (c.optBoolean("broadcast", true)) {
            sendUpdateBroadcast(pkg);
          }
          return describe();
        }
      case "clear":
        clear();
        return describe();
      case "observed":
        return observedJson();
      case "broadcast":
        {
          String pkg = c.optString("package", app != null ? app.getPackageName() : WILDCARD_PACKAGE);
          sendUpdateBroadcast(pkg);
          return new JSONObject().put("broadcast", ACTION_UPDATE).put("package", pkg);
        }
      default:
        throw new IllegalArgumentException(
            "unknown phenotype op: " + op + " (expected status|set|remove|clear|observed|broadcast)");
    }
  }

  public JSONObject describe() throws JSONException {
    JSONObject ov = new JSONObject();
    for (Map.Entry<String, Map<String, Object>> e : overrides.entrySet()) {
      JSONObject pkgObj = new JSONObject();
      for (Map.Entry<String, Object> f : e.getValue().entrySet()) {
        pkgObj.put(f.getKey(), f.getValue());
      }
      ov.put(e.getKey(), pkgObj);
    }
    JSONObject out = new JSONObject();
    out.put("authority", AUTHORITY);
    out.put("overrides", ov);
    out.put("observedPackages", observed.size());
    return out;
  }

  public JSONObject observedJson() throws JSONException {
    JSONObject obs = new JSONObject();
    for (Map.Entry<String, Set<String>> e : observed.entrySet()) {
      JSONArray keys = new JSONArray();
      Set<String> sorted = new LinkedHashSet<>(e.getValue());
      for (String k : sorted) keys.put(k);
      obs.put(e.getKey(), keys);
    }
    return new JSONObject().put("observed", obs);
  }

  private static String normalizePackage(String pkg) {
    if (pkg == null || pkg.isBlank()) return WILDCARD_PACKAGE;
    return pkg.trim();
  }

  public static boolean asBoolean(Object v, boolean fallback) {
    if (v instanceof Boolean b) return b;
    if (v instanceof Number n) return n.doubleValue() != 0.0;
    if (v == null) return fallback;
    String s = String.valueOf(v).trim().toLowerCase(Locale.ROOT);
    if ("true".equals(s) || "1".equals(s)) return true;
    if ("false".equals(s) || "0".equals(s)) return false;
    return fallback;
  }
}
