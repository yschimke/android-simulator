package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BooleanSupplier;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The simulator's user-facing control panels: plugin and built-in {@link ControlPanel}s (Wear
 * Health Services, location, …) that sim.coo.ee and the desktop simulator draw beside the device.
 *
 * <p>The {@code controls} command lists them ({@code op: "list"}, the default) and changes them
 * ({@code op: "set", panel, values: {key: value}}). Each main-loop cycle, at most every {@link
 * #POLL_MILLIS}, {@link #poll} compares every panel's {@link ControlPanel#isActive()} and {@link
 * ControlPanel#values()} with what it last reported and emits a {@code controls} event, {@code
 * {"event":"controls","panel":{…}}}, for each that changed, so a host can open a panel when the
 * app starts using it and keep its controls in step.
 */
public final class SimulatorControls {

  /** How often, at most, panels are polled for changes. */
  static final long POLL_MILLIS = 250;

  private static final Pattern PANEL_ID = Pattern.compile("[A-Za-z][A-Za-z0-9_-]{0,39}");

  private static final class Entry {
    final ControlPanel panel;
    final Map<String, ControlSpec> specs = new LinkedHashMap<>();
    /** What was last reported: {@code active} and {@code values}, as a string. */
    String reported;

    /** The panel's own document, base64, or null for the one the host writes. */
    final String document;

    Entry(ControlPanel panel) {
      this.panel = panel;
      byte[] bytes = panel.document();
      this.document =
          bytes == null || bytes.length == 0
              ? null
              : java.util.Base64.getEncoder().encodeToString(bytes);
      for (ControlSpec spec : panel.controls()) {
        if (specs.put(spec.key(), spec) != null) {
          throw new IllegalArgumentException(
              "panel " + panel.id() + " has two controls keyed " + spec.key());
        }
      }
    }
  }

  private static final Map<String, Entry> panels = new LinkedHashMap<>();
  private static final List<BooleanSupplier> locationUsage =
      new java.util.concurrent.CopyOnWriteArrayList<>();
  private static long lastPollNanos;

  private SimulatorControls() {}

  /** Adds {@code panel}, replacing any panel with the same id. */
  public static synchronized void register(ControlPanel panel) {
    String id = panel.id();
    if (id == null || !PANEL_ID.matcher(id).matches()) {
      throw new IllegalArgumentException("control panel id must match " + PANEL_ID + ": " + id);
    }
    panels.put(id, new Entry(panel));
  }

  /** Removes the panel {@code id}, if any. */
  public static synchronized void unregister(String id) {
    panels.remove(id);
  }

  /** Adds a signal that the app is using location now; see {@link LocationControls}. */
  public static void addLocationUsage(BooleanSupplier inUse) {
    if (inUse != null) locationUsage.add(inUse);
  }

  /** Whether any {@link #addLocationUsage} signal reports location in use. */
  static boolean locationInUse() {
    for (BooleanSupplier s : locationUsage) {
      try {
        if (s.getAsBoolean()) return true;
      } catch (RuntimeException e) {
        // A plugin's signal that throws is not "in use".
      }
    }
    return false;
  }

  /** Forgets every panel and signal, for tests and a new session. */
  public static synchronized void reset() {
    panels.clear();
    locationUsage.clear();
    lastPollNanos = 0;
  }

  /** The {@code controls} command. */
  public static synchronized JSONObject command(JSONObject c) throws Exception {
    String op = c.optString("op", "list");
    switch (op) {
      case "list":
        return list();
      case "document":
        {
          // A panel's own Remote Compose document: fetched once by a host that plays it, rather
          // than sent with every change.
          String id = c.getString("panel");
          Entry entry = panels.get(id);
          if (entry == null) throw new IllegalArgumentException("no control panel " + id);
          return new JSONObject().put("panel", id).put("document", entry.document == null ? JSONObject.NULL : entry.document);
        }
      case "set":
        {
          String id = c.getString("panel");
          Entry entry = panels.get(id);
          if (entry == null) throw new IllegalArgumentException("no control panel " + id);
          JSONObject values = c.optJSONObject("values");
          if (values == null) {
            // {"panel":"whs","key":"steps","value":1200}: one value, as a slider sends it.
            values = new JSONObject().put(c.getString("key"), c.get("value"));
          }
          entry.panel.setValues(coerce(entry, values));
          // The reply is the caller's alone: the next poll still sends the change as an event, so
          // every other client (a browser, the desktop's Controls window) sees it too.
          return new JSONObject().put("panel", describe(entry));
        }
      default:
        throw new IllegalArgumentException(
            "controls op must be list, set or document, not " + op);
    }
  }

  private static JSONObject coerce(Entry entry, JSONObject values) throws JSONException {
    JSONObject out = new JSONObject();
    Iterator<String> keys = values.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      ControlSpec spec = entry.specs.get(key);
      if (spec == null) {
        throw new IllegalArgumentException(
            "control panel " + entry.panel.id() + " has no control " + key);
      }
      out.put(key, spec.coerce(values.get(key)));
    }
    if (out.length() == 0) throw new IllegalArgumentException("controls set needs a value");
    return out;
  }

  /** Every panel, ordered, with its controls, values and whether it is active. */
  static synchronized JSONObject list() throws JSONException {
    JSONArray out = new JSONArray();
    for (Entry entry : ordered()) out.put(describe(entry));
    return new JSONObject().put("panels", out);
  }

  /**
   * Emits a {@code controls} event through {@code protocol} for each panel whose activity or
   * values changed since it was last reported, at most every {@link #POLL_MILLIS}.
   */
  static void poll(Protocol protocol) {
    poll(protocol, System.nanoTime());
  }

  static void poll(Protocol protocol, long now) {
    List<JSONObject> changed = new ArrayList<>();
    synchronized (SimulatorControls.class) {
      if (panels.isEmpty()) return;
      if (lastPollNanos != 0 && now - lastPollNanos < POLL_MILLIS * 1_000_000L) return;
      lastPollNanos = now;
      for (Entry entry : ordered()) {
        JSONObject described;
        try {
          described = describe(entry);
        } catch (RuntimeException | JSONException e) {
          continue;
        }
        String print = fingerprint(described);
        if (!print.equals(entry.reported)) {
          entry.reported = print;
          changed.add(described);
        }
      }
    }
    if (protocol == null) return;
    for (JSONObject described : changed) {
      try {
        protocol.event("controls", new JSONObject().put("panel", described));
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }
  }

  private static List<Entry> ordered() {
    List<Entry> list = new ArrayList<>(panels.values());
    list.sort(
        (a, b) -> {
          int byOrder = Integer.compare(a.panel.order(), b.panel.order());
          return byOrder != 0 ? byOrder : a.panel.id().compareTo(b.panel.id());
        });
    return list;
  }

  private static JSONObject describe(Entry entry) throws JSONException {
    ControlPanel panel = entry.panel;
    JSONArray controls = new JSONArray();
    for (ControlSpec spec : entry.specs.values()) controls.put(spec.toJson());
    JSONObject values = panel.values();
    return new JSONObject()
        .put("id", panel.id())
        .put("title", panel.title())
        .put("order", panel.order())
        .put("active", panel.isActive())
        .put("featured", panel.isFeatured())
        .put("document", entry.document != null)
        .put("controls", controls)
        .put("values", values == null ? new JSONObject() : values);
  }

  /**
   * What a change is judged by: activity and values, not the (fixed) controls. Only {@link #poll}
   * records it, since events are what every control-channel client hears.
   */
  private static String fingerprint(JSONObject described) {
    return described.opt("active") + " " + described.opt("values");
  }
}
