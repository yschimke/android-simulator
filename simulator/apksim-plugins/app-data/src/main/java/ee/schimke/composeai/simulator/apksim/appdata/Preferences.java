package ee.schimke.composeai.simulator.apksim.appdata;

import android.content.Context;
import android.content.SharedPreferences;
import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code prefs} and {@code datastore}: the app's SharedPreferences, read and changed through its own, so its listeners
 * hear of a change; and its Preferences DataStores, whose files are only read, since a DataStore keeps a copy in memory
 * and has no way to be told.
 */
final class Preferences {
  private static final String PREFS_USAGE =
      "error: usage: prefs [get NAME|set NAME KEY boolean|int|long|float|string|set VALUE|remove NAME KEY|clear NAME]"
          + " (%20 for a space in a name, a key or a value)";

  private Preferences() {}

  /** Away from the main thread, so that the app's listeners are called on it as they expect, by the framework. */
  static String prefs(Context app, String[] a) throws JSONException {
    String op = a.length > 1 ? a[1] : "";
    boolean right = switch (op) {
      case "" -> true;
      case "get", "clear" -> a.length == 3;
      case "remove" -> a.length == 4;
      case "set" -> a.length >= 5;
      default -> false;
    };
    if (!right) throw new Words.Usage(PREFS_USAGE);
    Set<String> names = names(new File(app.getDataDir(), "shared_prefs"), ".xml");
    if (op.isEmpty()) {
      JSONObject all = new JSONObject();
      for (String name : names) all.put(name, entries(app.getSharedPreferences(name, Context.MODE_PRIVATE).getAll()));
      return all.toString();
    }
    String name = Words.plain(a[2]);
    if (name.indexOf('/') >= 0) throw new Words.Usage("error: a preferences name has no /: " + name);
    if (!op.equals("set") && !names.contains(name)) {
      throw new Words.Usage("error: no preferences " + name + (names.isEmpty() ? " (the app has none)" : " (there are " + String.join(", ", names) + ")"));
    }
    SharedPreferences prefs = app.getSharedPreferences(name, Context.MODE_PRIVATE);
    if (op.equals("get")) return entries(prefs.getAll()).toString();
    SharedPreferences.Editor to = prefs.edit();
    switch (op) {
      case "clear" -> to.clear();
      case "remove" -> to.remove(Words.plain(a[3]));
      default -> {
        String key = Words.plain(a[3]), value = Words.plain(String.join(" ", Arrays.copyOfRange(a, 5, a.length)));
        try {
          switch (a[4]) {
            case "boolean" -> {
              if (!value.matches("true|false")) throw new Words.Usage("error: a boolean is true or false, not " + value);
              to.putBoolean(key, value.equals("true"));
            }
            case "int" -> to.putInt(key, Integer.parseInt(value));
            case "long" -> to.putLong(key, Long.parseLong(value));
            case "float" -> to.putFloat(key, Float.parseFloat(value));
            case "string" -> to.putString(key, value);
            case "set" -> {
              JSONArray given = new JSONArray(value);
              Set<String> strings = new LinkedHashSet<>();
              for (int i = 0; i < given.length(); i++) strings.add(given.getString(i));
              to.putStringSet(key, strings);
            }
            default -> {
              throw new Words.Usage(PREFS_USAGE);
            }
          }
        } catch (NumberFormatException | JSONException e) {
          throw new Words.Usage("error: " + value + " is no " + (a[4].equals("set") ? "JSON array of strings" : a[4]));
        }
      }
    }
    if (!to.commit()) throw new Words.Usage("error: the preferences could not be written");
    return "ok";
  }

  /** The files of a folder with that ending, without it. */
  private static Set<String> names(File dir, String ending) {
    Set<String> names = new TreeSet<>();
    String[] files = dir.list();
    if (files != null) for (String f : files) if (f.endsWith(ending)) names.add(f.substring(0, f.length() - ending.length()));
    return names;
  }

  /** SharedPreferences takes null for a key and in a set. */
  private static List<Object> sorted(Set<?> of) {
    List<Object> all = new ArrayList<>(of);
    all.sort(Comparator.comparing(String::valueOf));
    return all;
  }

  private static JSONObject entries(Map<String, ?> all) throws JSONException {
    JSONObject o = new JSONObject();
    for (Object each : sorted(all.keySet())) {
      String key = (String) each;
      Object v = all.get(key);
      String type = v instanceof Set ? "set" : v == null ? "string" : v instanceof byte[] ? "bytes" : v.getClass().getSimpleName().toLowerCase(Locale.ROOT).replace("integer", "int");
      Object value = v instanceof Set<?> s ? new JSONArray(sorted(s)) : v instanceof byte[] b ? Base64.getEncoder().encodeToString(b)
          : v instanceof Number n && !Double.isFinite(n.doubleValue()) ? v.toString()
          : v instanceof Float f ? Double.valueOf(f.toString()) : v == null ? JSONObject.NULL : v;  // 0.1f is 0.1 to who reads it
      o.put(String.valueOf(key), new JSONObject().put("type", type).put("value", value));
    }
    return o;
  }

  static String datastore(Context app, String[] a) throws JSONException, IOException {
    File dir = new File(app.getFilesDir(), "datastore");
    String ending = ".preferences_pb";
    Set<String> names = names(dir, ending);
    JSONObject all = new JSONObject();
    if (a.length > 2) throw new Words.Usage("error: usage: datastore [NAME]");
    if (a.length == 2) {
      String name = Words.plain(a[1]);
      if (name.endsWith(ending)) name = name.substring(0, name.length() - ending.length());
      if (!names.contains(name)) throw new Words.Usage("error: no DataStore " + name + (names.isEmpty() ? " (the app has none)" : " (there are " + String.join(", ", names) + ")"));
      return entries(preferences(new File(dir, name + ending))).toString();
    }
    for (String name : names) {
      try {
        all.put(name, entries(preferences(new File(dir, name + ending))));
      } catch (IOException e) {
        all.put(name, new JSONObject().put("error", Words.oneLine(e)));
      }
    }
    return all.toString();
  }

  /** A field of a protobuf message: a number, or bytes. */
  private record Field(int number, long value, ByteBuffer bytes) {}

  /** androidx.datastore's preferences.proto: PreferenceMap { map&lt;string, Value&gt; preferences = 1 }. */
  private static Map<String, Object> preferences(File file) throws IOException {
    Map<String, Object> all = new LinkedHashMap<>();
    try {
      for (Field entry : fields(ByteBuffer.wrap(Files.readAllBytes(file.toPath())))) {
        if (entry.number != 1) continue;
        String key = "";
        Object value = null;
        for (Field f : fields(entry.bytes)) {
          if (f.number == 1) key = string(f.bytes);
          else if (f.number == 2) for (Field v : fields(f.bytes)) value = value(v);
        }
        all.put(key, value);
      }
    } catch (RuntimeException e) {
      throw new IOException(file.getName() + " is not a Preferences DataStore's", e);
    }
    return all;
  }

  private static Object value(Field v) {
    return switch (v.number) {
      case 1 -> v.value != 0;
      case 2 -> Float.intBitsToFloat((int) v.value);
      case 3 -> (int) v.value;
      case 4 -> v.value;
      case 5 -> string(v.bytes);
      case 6 -> {
        Set<String> strings = new LinkedHashSet<>();
        for (Field s : fields(v.bytes)) strings.add(string(s.bytes));
        yield strings;
      }
      case 7 -> Double.longBitsToDouble(v.value);
      case 8 -> {
        byte[] b = new byte[v.bytes.remaining()];
        v.bytes.duplicate().get(b);
        yield b;
      }
      default -> null;
    };
  }

  private static String string(ByteBuffer b) {
    return StandardCharsets.UTF_8.decode(b.duplicate()).toString();
  }

  private static List<Field> fields(ByteBuffer in) {
    List<Field> all = new ArrayList<>();
    in = in.duplicate().order(ByteOrder.LITTLE_ENDIAN);
    while (in.hasRemaining()) {
      long tag = varint(in);
      int number = (int) (tag >>> 3);
      switch ((int) tag & 7) {
        case 0 -> all.add(new Field(number, varint(in), null));
        case 1 -> all.add(new Field(number, in.getLong(), null));
        case 5 -> all.add(new Field(number, in.getInt(), null));
        case 2 -> {
          int length = Math.toIntExact(varint(in));
          all.add(new Field(number, 0, in.slice(in.position(), length)));
          in.position(in.position() + length);
        }
        default -> throw new IllegalArgumentException("wire type " + (tag & 7));
      }
    }
    return all;
  }

  private static long varint(ByteBuffer in) {
    long v = 0;
    for (int shift = 0; shift < 64; shift += 7) {
      byte b = in.get();
      v |= (long) (b & 0x7f) << shift;
      if (b >= 0) return v;
    }
    throw new IllegalArgumentException("a varint of over 64 bits");
  }
}
