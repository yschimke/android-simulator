package ee.schimke.composeai.simulator;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A device's preconfigured state: what {@code --state <file>} (JSON or YAML, repeatable) says the
 * simulator should start as.
 *
 * <p>The document is a map of control-channel command names to their arguments, so anything a
 * command can set can be preset, and nothing is a second vocabulary to learn:
 *
 * <pre>
 * schema: android-simulator-state/v1
 * name: signed-in-user-on-low-battery
 * auth:    { email: pro@example.com, displayName: Pro User, fidoAvailable: false }
 * battery: { level: 12, plugged: none }
 * pay:     { readyToPay: false }
 * </pre>
 *
 * A section's value is one object, or a list of them applied in order. The launcher merges several
 * files by concatenating each section's list, so a later file adds to or overrides an earlier one
 * (an engine applies its entries in order, last write wins).
 *
 * <p>Two kinds of consumer read it. An engine that installs before {@code Application.onCreate}
 * (the Play services ones) calls {@link #take} at install and applies its entries as its baseline,
 * so the app's first read sees them. {@link Session} then applies every section nobody took as a
 * control command, once the session starts. {@link #take} marks a section consumed, so no entry is
 * applied twice.
 *
 * <p>The built-in defaults stay in the engines; a state document only overrides them, and an engine
 * reset ({@code clear}) returns to the document's values, not past them.
 */
public final class LaunchState {

  /** The system property: inline JSON (starts with {@code {}), or the path of a JSON file. */
  public static final String PROPERTY = "composeai.simulator.state";

  public static final String SCHEMA = "android-simulator-state/v1";

  /** Keys that describe the document and are never commands. */
  private static final Set<String> METADATA =
      Collections.unmodifiableSet(
          new HashSet<>(java.util.Arrays.asList("schema", "name", "description")));

  private static Map<String, List<JSONObject>> sections;
  private static final Set<String> taken = new HashSet<>();
  private static String name;

  private LaunchState() {}

  /** The entries of {@code section}, in order, marking it consumed; empty when none. */
  public static synchronized List<JSONObject> take(String section) {
    load();
    List<JSONObject> entries = sections.get(section);
    if (entries == null) return Collections.emptyList();
    taken.add(section);
    return entries;
  }

  /** Sections nothing {@link #take}s, in document order, for {@link Session} to apply. */
  public static synchronized Map<String, List<JSONObject>> remaining() {
    load();
    Map<String, List<JSONObject>> out = new LinkedHashMap<>();
    for (Map.Entry<String, List<JSONObject>> e : sections.entrySet()) {
      if (!taken.contains(e.getKey())) out.put(e.getKey(), e.getValue());
    }
    return out;
  }

  /** The document's {@code name}, or null. */
  public static synchronized String name() {
    load();
    return name;
  }

  /** Whether a state document was given. */
  public static synchronized boolean present() {
    load();
    return !sections.isEmpty();
  }

  /**
   * Parses a document into its sections. Throws {@link IllegalArgumentException} for a malformed
   * one, naming the key: a typo in a state file should stop the launch, not silently leave a
   * default in place.
   */
  public static Map<String, List<JSONObject>> parse(JSONObject document) {
    Map<String, List<JSONObject>> out = new LinkedHashMap<>();
    String schema = document.optString("schema", SCHEMA);
    if (!SCHEMA.equals(schema)) {
      throw new IllegalArgumentException(
          "state schema '" + schema + "' is not supported; expected " + SCHEMA);
    }
    Iterator<String> keys = document.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if (METADATA.contains(key)) continue;
      if (key.equals("include") || key.equals("devices")) {
        // The launcher resolves both (StateFiles); here they would be silently wrong.
        throw new IllegalArgumentException(
            "state key '" + key + "' is resolved by --state; send its sections instead");
      }
      Object value = document.opt(key);
      List<JSONObject> entries = new ArrayList<>();
      try {
        if (value instanceof JSONObject) {
          entries.add((JSONObject) value);
        } else if (value instanceof JSONArray) {
          JSONArray array = (JSONArray) value;
          for (int i = 0; i < array.length(); i++) entries.add(array.getJSONObject(i));
        } else {
          throw new IllegalArgumentException(
              "state section '" + key + "' must be an object or a list of objects");
        }
      } catch (JSONException e) {
        throw new IllegalArgumentException(
            "state section '" + key + "' must be an object or a list of objects", e);
      }
      out.put(key, entries);
    }
    return out;
  }

  /** Replaces what is loaded, for tests and the {@code configure} command. */
  public static synchronized void load(JSONObject document) {
    sections = parse(document);
    name = document.optString("name", null);
    taken.clear();
  }

  /** Forgets everything, so the next call reads the property again. For tests. */
  public static synchronized void reset() {
    sections = null;
    name = null;
    taken.clear();
  }

  private static void load() {
    if (sections != null) return;
    String value = System.getProperty(PROPERTY);
    if (value == null || value.trim().isEmpty()) {
      sections = Collections.emptyMap();
      return;
    }
    try {
      String text = value.trim();
      if (!text.startsWith("{")) {
        text =
            new String(
                java.nio.file.Files.readAllBytes(java.nio.file.Paths.get(text)),
                java.nio.charset.StandardCharsets.UTF_8);
      }
      JSONObject document = new JSONObject(text);
      sections = parse(document);
      name = document.optString("name", null);
    } catch (java.io.IOException | JSONException e) {
      throw new IllegalStateException("cannot read " + PROPERTY + ": " + e.getMessage(), e);
    }
  }
}
