package ee.schimke.composeai.simulator;

import android.content.ComponentName;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Parcelable;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code android-values/1} ({@code docs/schema/android-values.schema.json}): an {@code Intent} and a
 * {@code Bundle} as typed JSON that any peer can read and write, not only another Robolectric JVM.
 *
 * <p>An intent is {@code {action, data, type, identifier, package, component, categories, flags,
 * extras}}, each only when set. A bundle is {@code {key: [tag, value]}}: {@code s} a string, {@code
 * i} an int, {@code l} a long, {@code z} a boolean, {@code f} a float, {@code d} a double, {@code
 * c} a char sequence (as its text), {@code b} bytes (base64), {@code s[]} / {@code i[]} / {@code
 * l[]} / {@code z[]} / {@code f[]} / {@code d[]} arrays, {@code sl} / {@code il} array lists,
 * {@code u} a {@code Uri}, {@code bundle} a nested bundle, {@code intent} a nested intent, and
 * {@code null}. Any other value ({@code parcel}) is the one-entry bundle that holds it, marshalled
 * as {@link Parcels} marshals it: only a peer with the class reads it, as on a device.
 */
final class AndroidValues {

  private AndroidValues() {}

  /** [intent] as {@code android-values/1}. */
  static JSONObject intent(Intent intent) {
    Protocol.Json json = new Protocol.Json();
    if (intent.getAction() != null) json.put("action", intent.getAction());
    if (intent.getData() != null) json.put("data", intent.getData().toString());
    if (intent.getType() != null) json.put("type", intent.getType());
    if (intent.getIdentifier() != null) json.put("identifier", intent.getIdentifier());
    if (intent.getPackage() != null) json.put("package", intent.getPackage());
    ComponentName component = intent.getComponent();
    if (component != null) {
      json.put(
          "component",
          new Protocol.Json()
              .put("package", component.getPackageName())
              .put("class", component.getClassName())
              .object());
    }
    Set<String> categories = intent.getCategories();
    if (categories != null && !categories.isEmpty()) {
      JSONArray array = new JSONArray();
      for (String category : new java.util.TreeSet<>(categories)) array.put(category);
      json.put("categories", array);
    }
    if (intent.getFlags() != 0) json.put("flags", intent.getFlags());
    Bundle extras = intent.getExtras();
    if (extras != null && !extras.isEmpty()) json.put("extras", bundle(extras));
    return json.object();
  }

  /** The intent [json] describes. */
  static Intent intent(JSONObject json) {
    Intent intent = new Intent();
    if (json.has("action")) intent.setAction(json.optString("action"));
    Uri data = json.has("data") ? Uri.parse(json.optString("data")) : null;
    String type = json.has("type") ? json.optString("type") : null;
    if (data != null && type != null) intent.setDataAndType(data, type);
    else if (data != null) intent.setData(data);
    else if (type != null) intent.setType(type);
    if (json.has("identifier")) intent.setIdentifier(json.optString("identifier"));
    if (json.has("package")) intent.setPackage(json.optString("package"));
    JSONObject component = json.optJSONObject("component");
    if (component != null) {
      intent.setComponent(
          new ComponentName(component.optString("package"), component.optString("class")));
    }
    JSONArray categories = json.optJSONArray("categories");
    if (categories != null) {
      for (int i = 0; i < categories.length(); i++) intent.addCategory(categories.optString(i));
    }
    if (json.has("flags")) intent.setFlags(json.optInt("flags"));
    JSONObject extras = json.optJSONObject("extras");
    if (extras != null) intent.putExtras(bundle(extras));
    return intent;
  }

  /** [bundle] as {@code {key: [tag, value]}}. */
  static JSONObject bundle(Bundle bundle) {
    JSONObject json = new JSONObject();
    for (String key : new java.util.TreeSet<>(bundle.keySet())) {
      try {
        json.put(key, value(bundle, key));
      } catch (JSONException e) {
        throw new IllegalStateException(e);
      }
    }
    return json;
  }

  /** The bundle [json] describes. */
  static Bundle bundle(JSONObject json) {
    Bundle bundle = new Bundle();
    Iterator<String> keys = json.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      JSONArray tagged = json.optJSONArray(key);
      if (tagged == null || tagged.length() < 1) {
        throw new IllegalArgumentException("extra " + key + " is not [tag, value]");
      }
      put(bundle, key, tagged.optString(0), tagged.opt(1));
    }
    return bundle;
  }

  @SuppressWarnings("deprecation") // Bundle.get: the value of whatever type it is
  private static JSONArray value(Bundle bundle, String key) throws JSONException {
    Object v = bundle.get(key);
    JSONArray tagged = new JSONArray();
    if (v == null) return tagged.put("null").put(JSONObject.NULL);
    if (v instanceof String) return tagged.put("s").put(v);
    if (v instanceof Integer) return tagged.put("i").put(v);
    if (v instanceof Long) return tagged.put("l").put(v);
    if (v instanceof Boolean) return tagged.put("z").put(v);
    if (v instanceof Float) return tagged.put("f").put((double) (Float) v);
    if (v instanceof Double) return tagged.put("d").put(v);
    if (v instanceof CharSequence) return tagged.put("c").put(v.toString());
    if (v instanceof byte[]) {
      return tagged.put("b").put(Base64.getEncoder().encodeToString((byte[]) v));
    }
    if (v instanceof String[]) return tagged.put("s[]").put(new JSONArray((String[]) v));
    if (v instanceof int[]) {
      JSONArray array = new JSONArray();
      for (int x : (int[]) v) array.put(x);
      return tagged.put("i[]").put(array);
    }
    if (v instanceof long[]) {
      JSONArray array = new JSONArray();
      for (long x : (long[]) v) array.put(x);
      return tagged.put("l[]").put(array);
    }
    if (v instanceof boolean[]) {
      JSONArray array = new JSONArray();
      for (boolean x : (boolean[]) v) array.put(x);
      return tagged.put("z[]").put(array);
    }
    if (v instanceof float[]) {
      JSONArray array = new JSONArray();
      for (float x : (float[]) v) array.put((double) x);
      return tagged.put("f[]").put(array);
    }
    if (v instanceof double[]) {
      JSONArray array = new JSONArray();
      for (double x : (double[]) v) array.put(x);
      return tagged.put("d[]").put(array);
    }
    if (v instanceof ArrayList && allOf((List<?>) v, String.class)) {
      return tagged.put("sl").put(new JSONArray((List<?>) v));
    }
    if (v instanceof ArrayList && allOf((List<?>) v, Integer.class)) {
      return tagged.put("il").put(new JSONArray((List<?>) v));
    }
    if (v instanceof Uri) return tagged.put("u").put(v.toString());
    if (v instanceof Bundle) return tagged.put("bundle").put(bundle((Bundle) v));
    if (v instanceof Intent) return tagged.put("intent").put(intent((Intent) v));
    // Anything else: the one-entry bundle that holds it, marshalled.
    Bundle one = new Bundle();
    if (v instanceof Parcelable) one.putParcelable(key, (Parcelable) v);
    else if (v instanceof java.io.Serializable) one.putSerializable(key, (java.io.Serializable) v);
    else throw new IllegalArgumentException("extra " + key + " of " + v.getClass() + " cannot cross");
    return tagged.put("parcel").put(Parcels.encode(one));
  }

  private static boolean allOf(List<?> list, Class<?> type) {
    for (Object item : list) if (!type.isInstance(item)) return false;
    return true;
  }

  private static void put(Bundle bundle, String key, String tag, Object value) {
    switch (tag) {
      case "null":
        bundle.putString(key, null);
        return;
      case "s":
        bundle.putString(key, (String) value);
        return;
      case "i":
        bundle.putInt(key, ((Number) value).intValue());
        return;
      case "l":
        bundle.putLong(key, ((Number) value).longValue());
        return;
      case "z":
        bundle.putBoolean(key, (Boolean) value);
        return;
      case "f":
        bundle.putFloat(key, ((Number) value).floatValue());
        return;
      case "d":
        bundle.putDouble(key, ((Number) value).doubleValue());
        return;
      case "c":
        bundle.putCharSequence(key, (String) value);
        return;
      case "b":
        bundle.putByteArray(key, Base64.getDecoder().decode((String) value));
        return;
      case "s[]":
        {
          JSONArray array = (JSONArray) value;
          String[] out = new String[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = array.isNull(i) ? null : array.optString(i);
          bundle.putStringArray(key, out);
          return;
        }
      case "i[]":
        {
          JSONArray array = (JSONArray) value;
          int[] out = new int[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = array.optInt(i);
          bundle.putIntArray(key, out);
          return;
        }
      case "l[]":
        {
          JSONArray array = (JSONArray) value;
          long[] out = new long[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = array.optLong(i);
          bundle.putLongArray(key, out);
          return;
        }
      case "z[]":
        {
          JSONArray array = (JSONArray) value;
          boolean[] out = new boolean[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = array.optBoolean(i);
          bundle.putBooleanArray(key, out);
          return;
        }
      case "f[]":
        {
          JSONArray array = (JSONArray) value;
          float[] out = new float[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = (float) array.optDouble(i);
          bundle.putFloatArray(key, out);
          return;
        }
      case "d[]":
        {
          JSONArray array = (JSONArray) value;
          double[] out = new double[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = array.optDouble(i);
          bundle.putDoubleArray(key, out);
          return;
        }
      case "sl":
        {
          JSONArray array = (JSONArray) value;
          ArrayList<String> out = new ArrayList<>();
          for (int i = 0; i < array.length(); i++) out.add(array.isNull(i) ? null : array.optString(i));
          bundle.putStringArrayList(key, out);
          return;
        }
      case "il":
        {
          JSONArray array = (JSONArray) value;
          ArrayList<Integer> out = new ArrayList<>();
          for (int i = 0; i < array.length(); i++) out.add(array.optInt(i));
          bundle.putIntegerArrayList(key, out);
          return;
        }
      case "u":
        bundle.putParcelable(key, Uri.parse((String) value));
        return;
      case "bundle":
        bundle.putBundle(key, bundle((JSONObject) value));
        return;
      case "intent":
        bundle.putParcelable(key, intent((JSONObject) value));
        return;
      case "parcel":
        {
          Bundle one = Parcels.decode((String) value, Bundle.CREATOR);
          if (one != null) {
            one.setClassLoader(AndroidValues.class.getClassLoader());
            bundle.putAll(one);
          }
          return;
        }
      default:
        throw new IllegalArgumentException("extra " + key + " has no tag " + tag);
    }
  }
}
