package ee.schimke.composeai.simulator.plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * One user-facing control in a {@link ControlPanel}: a typed, range-bounded value a person can
 * change from sim.coo.ee or the desktop simulator, such as a step count, a heart rate, or a
 * latitude.
 *
 * <p>A spec is a description, not a widget: each host draws it with its own toolkit (DOM sliders
 * on the web, Swing on the desktop) and sends changes back as {@code controls} {@code set}
 * commands. The {@link #key()} is the control's value name in {@link ControlPanel#values()} and
 * {@link ControlPanel#setValues(JSONObject)}; {@code <panelId>.<key>} is its stable, global
 * variable name.
 *
 * <p>Specs are immutable; the {@code with...} methods return copies.
 */
public final class ControlSpec {

  /** What kind of value a control holds, and so how a host draws it. */
  public enum Type {
    /** A real number in {@code [min, max]}, drawn as a slider and a number field. */
    NUMBER,
    /** A whole number in {@code [min, max]}, drawn as a slider and a number field. */
    INTEGER,
    /** A boolean, drawn as a switch. */
    TOGGLE,
    /** One of {@link #options()}, drawn as a drop-down or segmented buttons. */
    CHOICE,
    /** Free text of at most {@link #maxLength()} characters. */
    TEXT,
    /** A button with no value: setting it (to {@code true}) performs the action. */
    ACTION,
    /**
     * Read-only output, such as an exercise's state or a signed-in account: text a panel reports
     * in {@link ControlPanel#values()} and a host shows, which no one sets.
     */
    STATUS
  }

  private static final Pattern KEY = Pattern.compile("[A-Za-z][A-Za-z0-9_]{0,39}");

  private final String key;
  private final String label;
  private final Type type;
  private final double min;
  private final double max;
  private final double step;
  private final String unit;
  private final List<String> options;
  private final int maxLength;
  private final String group;

  private ControlSpec(
      String key,
      String label,
      Type type,
      double min,
      double max,
      double step,
      String unit,
      List<String> options,
      int maxLength,
      String group) {
    if (!KEY.matcher(Objects.requireNonNull(key, "key")).matches()) {
      throw new IllegalArgumentException(
          "control key must match [A-Za-z][A-Za-z0-9_]{0,39}: " + key);
    }
    if (!(min <= max)) throw new IllegalArgumentException("min > max for " + key);
    this.key = key;
    this.label = Objects.requireNonNull(label, "label");
    this.type = type;
    this.min = min;
    this.max = max;
    this.step = step;
    this.unit = unit;
    this.options = Collections.unmodifiableList(new ArrayList<>(options));
    this.maxLength = maxLength;
    this.group = group;
  }

  /** A real-valued control in {@code [min, max]}, moved in increments of {@code step}. */
  public static ControlSpec number(String key, String label, double min, double max, double step) {
    return new ControlSpec(
        key, label, Type.NUMBER, min, max, step, null, Collections.emptyList(), 0, null);
  }

  /** A whole-number control in {@code [min, max]}. */
  public static ControlSpec integer(String key, String label, long min, long max) {
    return new ControlSpec(
        key, label, Type.INTEGER, min, max, 1, null, Collections.emptyList(), 0, null);
  }

  /** An on/off control. */
  public static ControlSpec toggle(String key, String label) {
    return new ControlSpec(key, label, Type.TOGGLE, 0, 1, 1, null, Collections.emptyList(), 0, null);
  }

  /** A control whose value is one of {@code options}. */
  public static ControlSpec choice(String key, String label, String... options) {
    if (options.length == 0) throw new IllegalArgumentException("a choice needs options: " + key);
    List<String> list = new ArrayList<>();
    Collections.addAll(list, options);
    return new ControlSpec(key, label, Type.CHOICE, 0, 0, 0, null, list, 0, null);
  }

  /** A free-text control of at most {@code maxLength} characters. */
  public static ControlSpec text(String key, String label, int maxLength) {
    if (maxLength < 1) throw new IllegalArgumentException("maxLength < 1 for " + key);
    return new ControlSpec(
        key, label, Type.TEXT, 0, 0, 0, null, Collections.emptyList(), maxLength, null);
  }

  /** A button: {@link ControlPanel#setValues} receives {@code {key: true}} when it is pressed. */
  public static ControlSpec action(String key, String label) {
    return new ControlSpec(key, label, Type.ACTION, 0, 0, 0, null, Collections.emptyList(), 0, null);
  }

  /**
   * A read-only line of output: {@link ControlPanel#values()} reports its text under {@code key},
   * hosts show it with {@code label}, and {@code controls set} refuses it.
   */
  public static ControlSpec status(String key, String label) {
    return new ControlSpec(key, label, Type.STATUS, 0, 0, 0, null, Collections.emptyList(), 0, null);
  }

  /** Whether this is {@link Type#STATUS} output rather than something a person sets. */
  public boolean isReadOnly() {
    return type == Type.STATUS;
  }

  /** A copy with a unit shown next to the value (for example {@code "bpm"} or {@code "°"}). */
  public ControlSpec withUnit(String unit) {
    return new ControlSpec(key, label, type, min, max, step, unit, options, maxLength, group);
  }

  /** A copy placed under the heading {@code group} within its panel. */
  public ControlSpec inGroup(String group) {
    return new ControlSpec(key, label, type, min, max, step, unit, options, maxLength, group);
  }

  public String key() {
    return key;
  }

  public String label() {
    return label;
  }

  public Type type() {
    return type;
  }

  public double min() {
    return min;
  }

  public double max() {
    return max;
  }

  public double step() {
    return step;
  }

  /** The unit shown next to the value, or {@code null}. */
  public String unit() {
    return unit;
  }

  public List<String> options() {
    return options;
  }

  public int maxLength() {
    return maxLength;
  }

  /** The heading this control sits under, or {@code null}. */
  public String group() {
    return group;
  }

  /**
   * {@code value} checked and normalised for this control (a {@link Double}, {@link Long}, {@link
   * Boolean} or {@link String}), or an {@link IllegalArgumentException} naming what is wrong. Hosts
   * call this before {@link ControlPanel#setValues}, so a panel only ever sees in-range values.
   */
  public Object coerce(Object value) {
    switch (type) {
      case NUMBER:
      case INTEGER:
        {
          double d;
          if (value instanceof Number) d = ((Number) value).doubleValue();
          else if (value instanceof String) {
            try {
              d = Double.parseDouble(((String) value).trim());
            } catch (NumberFormatException e) {
              throw bad(value);
            }
          } else throw bad(value);
          if (Double.isNaN(d) || d < min || d > max) {
            throw new IllegalArgumentException(
                key + " must be in [" + format(min) + ", " + format(max) + "], not " + value);
          }
          if (type == Type.INTEGER) {
            if (d != Math.floor(d)) throw bad(value);
            return (long) d;
          }
          return d;
        }
      case TOGGLE:
      case ACTION:
        if (value instanceof Boolean) return value;
        if ("true".equals(value) || "false".equals(value)) return Boolean.valueOf((String) value);
        throw bad(value);
      case CHOICE:
        if (value instanceof String && options.contains(value)) return value;
        throw new IllegalArgumentException(key + " must be one of " + options + ", not " + value);
      case TEXT:
        if (value instanceof String && ((String) value).length() <= maxLength) return value;
        throw new IllegalArgumentException(key + " must be text of at most " + maxLength);
      case STATUS:
        throw new IllegalArgumentException(key + " is read-only status");
      default:
        throw bad(value);
    }
  }

  private IllegalArgumentException bad(Object value) {
    return new IllegalArgumentException(
        "bad value for " + key + " (" + type.name().toLowerCase() + "): " + value);
  }

  private static Object format(double d) {
    return d == Math.floor(d) && !Double.isInfinite(d) ? (Object) (long) d : (Object) d;
  }

  /** The wire form sent to hosts in the {@code controls} command and event. */
  public JSONObject toJson() {
    try {
      JSONObject o = new JSONObject();
      o.put("key", key);
      o.put("label", label);
      o.put("type", type.name().toLowerCase());
      if (type == Type.NUMBER || type == Type.INTEGER) {
        o.put("min", format(min));
        o.put("max", format(max));
        o.put("step", format(step));
      }
      if (unit != null) o.put("unit", unit);
      if (type == Type.CHOICE) o.put("options", new JSONArray(options));
      if (type == Type.TEXT) o.put("maxLength", maxLength);
      if (group != null) o.put("group", group);
      return o;
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
  }
}
