package ee.schimke.composeai.simulator;

import android.content.ClipData;
import android.content.ClipDescription;
import android.content.ComponentName;
import android.content.ContentValues;
import android.content.Intent;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.util.Size;
import android.util.SizeF;
import android.util.SparseArray;
import java.util.ArrayList;
import java.util.Base64;
import java.util.Iterator;
import java.util.List;
import java.util.Set;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code android-values/1} ({@code docs/schema/android-values.schema.json}): the Android values
 * that cross between a device's nodes, as typed JSON that any peer can read and write, not only
 * another Robolectric JVM.
 *
 * <p>An intent is {@code {action, data, type, identifier, package, component, categories, flags,
 * extras, clipData, selector, sourceBounds}}, each only when set. A bundle is {@code {key: [tag, value]}}: {@code
 * s} a string, {@code i} an int, {@code l} a long, {@code h} a short, {@code y} a byte, {@code z} a
 * boolean, {@code f} a float, {@code d} a double, {@code c} a char sequence (as its text), {@code b}
 * bytes (base64), {@code s[]} / {@code i[]} / {@code l[]} / {@code z[]} / {@code f[]} / {@code d[]}
 * arrays, {@code sl} / {@code il} array lists, {@code c[]} / {@code cl} a char sequence array or array
 * list (as their text), {@code size} / {@code sizeF} a {@code Size} / {@code SizeF} as {@code [width,
 * height]}, {@code p[]} / {@code pl} / {@code sparse} a parcelable
 * array, array list or sparse array (each element itself a tagged parcelable value; a sparse array's
 * as {@code [key, element]}), {@code u} a {@code Uri}, {@code bundle} a nested
 * bundle, {@code intent} a nested intent, {@code binder} a binder ({@link BinderParcels#ref}), {@code
 * parcelable} any other {@code Parcelable} as its class and its parcel's {@code binder-wire/1} items
 * ({@link #parcelable}), and {@code null}. A value none of those carries ({@code parcel}: a {@code
 * Serializable}, or a parcelable holding a file descriptor) is the one-entry bundle that holds it,
 * marshalled as {@link Parcels} marshals it: only a Robolectric peer with the class reads it.
 *
 * <p>A {@code ContentValues} is a bundle of the scalar tags; a {@code ClipData} is {@code
 * {label, mimeTypes, items: [{text, htmlText, uri, intent}]}}.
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
    if (intent.getClipData() != null) json.put("clipData", clip(intent.getClipData()));
    if (intent.getSelector() != null) json.put("selector", intent(intent.getSelector()));
    Rect bounds = intent.getSourceBounds();
    if (bounds != null) {
      json.put(
          "sourceBounds",
          new JSONArray().put(bounds.left).put(bounds.top).put(bounds.right).put(bounds.bottom));
    }
    return json.object();
  }

  /** [intent] as {@code android-values/1}, or {@link JSONObject#NULL} for null. */
  static Object intentOrNull(Intent intent) {
    return intent == null ? JSONObject.NULL : intent(intent);
  }

  /** The intent at [key] of [body], or null when it is null or absent. */
  static Intent intent(JSONObject body, String key) {
    JSONObject json = body.optJSONObject(key);
    return json == null ? null : intent(json);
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
    JSONObject clip = json.optJSONObject("clipData");
    if (clip != null) intent.setClipData(clip(clip));
    JSONObject selector = json.optJSONObject("selector");
    if (selector != null) intent.setSelector(intent(selector));
    JSONArray bounds = json.optJSONArray("sourceBounds");
    if (bounds != null) {
      intent.setSourceBounds(
          new Rect(bounds.optInt(0), bounds.optInt(1), bounds.optInt(2), bounds.optInt(3)));
    }
    return intent;
  }

  /** [bundle] as {@code android-values/1}, or {@link JSONObject#NULL} for null. */
  static Object bundleOrNull(Bundle bundle) {
    return bundle == null ? JSONObject.NULL : bundle(bundle);
  }

  /** The bundle at [key] of [body], or null when it is null or absent. */
  static Bundle bundle(JSONObject body, String key) {
    JSONObject json = body.optJSONObject(key);
    return json == null ? null : bundle(json);
  }

  /** [values] as a bundle of scalar tags, or {@link JSONObject#NULL} for null. */
  static Object contentValues(ContentValues values) {
    if (values == null) return JSONObject.NULL;
    JSONObject json = new JSONObject();
    try {
      for (String key : new java.util.TreeSet<>(values.keySet())) {
        json.put(key, scalar(values.get(key), key));
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return json;
  }

  /** The content values at [key] of [body], or null when it is null or absent. */
  static ContentValues contentValues(JSONObject body, String key) {
    JSONObject json = body.optJSONObject(key);
    if (json == null) return null;
    ContentValues values = new ContentValues();
    Iterator<String> keys = json.keys();
    while (keys.hasNext()) {
      String name = keys.next();
      JSONArray tagged = json.optJSONArray(name);
      if (tagged == null || tagged.length() < 1) {
        throw new IllegalArgumentException("value " + name + " is not [tag, value]");
      }
      Object value = tagged.opt(1);
      switch (tagged.optString(0)) {
        case "null":
          values.putNull(name);
          break;
        case "s":
          values.put(name, (String) value);
          break;
        case "i":
          values.put(name, ((Number) value).intValue());
          break;
        case "l":
          values.put(name, ((Number) value).longValue());
          break;
        case "h":
          values.put(name, ((Number) value).shortValue());
          break;
        case "y":
          values.put(name, ((Number) value).byteValue());
          break;
        case "z":
          values.put(name, (Boolean) value);
          break;
        case "f":
          values.put(name, (float) realOf(value));
          break;
        case "d":
          values.put(name, realOf(value));
          break;
        case "b":
          values.put(name, Base64.getDecoder().decode((String) value));
          break;
        default:
          throw new IllegalArgumentException(
              "value " + name + " has no content-values tag " + tagged.optString(0));
      }
    }
    return values;
  }

  /** [clip] as {@code {label, mimeTypes, items}}, or {@link JSONObject#NULL} for null. */
  static Object clipOrNull(ClipData clip) {
    return clip == null ? JSONObject.NULL : clip(clip);
  }

  static JSONObject clip(ClipData clip) {
    Protocol.Json json = new Protocol.Json();
    ClipDescription description = clip.getDescription();
    if (description.getLabel() != null) json.put("label", description.getLabel().toString());
    JSONArray types = new JSONArray();
    for (int i = 0; i < description.getMimeTypeCount(); i++) types.put(description.getMimeType(i));
    json.put("mimeTypes", types);
    android.os.PersistableBundle extras = description.getExtras();
    if (extras != null && !extras.isEmpty()) json.put("extras", bundle(bundleOf(extras)));
    JSONArray items = new JSONArray();
    for (int i = 0; i < clip.getItemCount(); i++) {
      ClipData.Item item = clip.getItemAt(i);
      Protocol.Json one = new Protocol.Json();
      if (item.getText() != null) one.put("text", item.getText().toString());
      if (item.getHtmlText() != null) one.put("htmlText", item.getHtmlText());
      if (item.getUri() != null) one.put("uri", item.getUri().toString());
      if (item.getIntent() != null) one.put("intent", intent(item.getIntent()));
      items.put(one.object());
    }
    return json.put("items", items).object();
  }

  /** The clip at [key] of [body], or null when it is null or absent. */
  static ClipData clip(JSONObject body, String key) {
    JSONObject json = body.optJSONObject(key);
    return json == null ? null : clip(json);
  }

  static ClipData clip(JSONObject json) {
    JSONArray types = json.optJSONArray("mimeTypes");
    String[] mimeTypes = new String[types == null ? 0 : types.length()];
    for (int i = 0; i < mimeTypes.length; i++) mimeTypes[i] = types.optString(i);
    ClipDescription description =
        new ClipDescription(json.has("label") ? json.optString("label") : null, mimeTypes);
    JSONObject extras = json.optJSONObject("extras");
    if (extras != null) description.setExtras(persistableOf(bundle(extras)));
    JSONArray items = json.optJSONArray("items");
    ClipData clip = null;
    for (int i = 0; items != null && i < items.length(); i++) {
      JSONObject one = items.optJSONObject(i);
      ClipData.Item item =
          new ClipData.Item(
              one.has("text") ? one.optString("text") : null,
              one.has("htmlText") ? one.optString("htmlText") : null,
              one.optJSONObject("intent") != null ? intent(one.optJSONObject("intent")) : null,
              one.has("uri") ? Uri.parse(one.optString("uri")) : null);
      if (clip == null) clip = new ClipData(description, item);
      else clip.addItem(item);
    }
    if (clip == null) throw new IllegalArgumentException("a clip of no items");
    return clip;
  }

  /** [persistable] as a Bundle, its nested PersistableBundles as nested Bundles. */
  @SuppressWarnings("deprecation") // BaseBundle.get: the value of whatever type it is
  private static Bundle bundleOf(android.os.PersistableBundle persistable) {
    Bundle bundle = new Bundle(persistable);
    for (String key : persistable.keySet()) {
      Object value = persistable.get(key);
      if (value instanceof android.os.PersistableBundle) {
        bundle.putBundle(key, bundleOf((android.os.PersistableBundle) value));
      }
    }
    return bundle;
  }

  /**
   * [bundle] as a PersistableBundle: the types one holds (strings, ints, longs, doubles, booleans,
   * their arrays, nested bundles); a value of any other type is refused, as setExtras would.
   */
  @SuppressWarnings("deprecation")
  private static android.os.PersistableBundle persistableOf(Bundle bundle) {
    android.os.PersistableBundle out = new android.os.PersistableBundle();
    for (String key : bundle.keySet()) {
      Object v = bundle.get(key);
      if (v == null) out.putString(key, null);
      else if (v instanceof String) out.putString(key, (String) v);
      else if (v instanceof Integer) out.putInt(key, (Integer) v);
      else if (v instanceof Long) out.putLong(key, (Long) v);
      else if (v instanceof Double) out.putDouble(key, (Double) v);
      else if (v instanceof Boolean) out.putBoolean(key, (Boolean) v);
      else if (v instanceof String[]) out.putStringArray(key, (String[]) v);
      else if (v instanceof int[]) out.putIntArray(key, (int[]) v);
      else if (v instanceof long[]) out.putLongArray(key, (long[]) v);
      else if (v instanceof double[]) out.putDoubleArray(key, (double[]) v);
      else if (v instanceof boolean[]) out.putBooleanArray(key, (boolean[]) v);
      else if (v instanceof Bundle) out.putPersistableBundle(key, persistableOf((Bundle) v));
      else throw new IllegalArgumentException("clip extra " + key + " of " + v.getClass());
    }
    return out;
  }

  /**
   * [value] as {@code {class, items}}: its class and what its {@code writeToParcel} wrote, as
   * {@code binder-wire/1} items. Throws {@link IllegalArgumentException} when an item has no
   * binder-wire form (a file descriptor).
   */
  static JSONObject parcelable(Parcelable value) {
    Parcel parcel = Parcel.obtain();
    try {
      value.writeToParcel(parcel, 0);
      return new Protocol.Json()
          .put("class", value.getClass().getName())
          .put("items", ParcelItems.encode(parcel))
          .object();
    } finally {
      parcel.recycle();
    }
  }

  /** The parcelable [json] describes ({@link #parcelable}), made by [creator]. */
  static <T> T parcelable(JSONObject json, Parcelable.Creator<T> creator) {
    Parcel parcel = Parcel.obtain();
    try {
      ParcelItems.decode(parcel, json.getJSONArray("items"));
      return creator.createFromParcel(parcel);
    } catch (JSONException e) {
      throw new IllegalArgumentException(e);
    } finally {
      parcel.recycle();
    }
  }

  /** The parcelable [json] describes, made by its class's {@code CREATOR}. */
  private static Parcelable parcelable(JSONObject json) {
    String name = json.optString("class");
    try {
      Class<?> type = Class.forName(name, true, AndroidValues.class.getClassLoader());
      Parcelable.Creator<?> creator =
          (Parcelable.Creator<?>) type.getField("CREATOR").get(null);
      return (Parcelable) parcelable(json, creator);
    } catch (ReflectiveOperationException | ClassCastException e) {
      throw new IllegalArgumentException("no Parcelable " + name, e);
    }
  }

  /** A scalar as {@code [tag, value]}: what a ContentValues holds. */
  private static JSONArray scalar(Object v, String key) {
    JSONArray tagged = new JSONArray();
    if (v == null) return tagged.put("null").put(JSONObject.NULL);
    if (v instanceof String) return tagged.put("s").put(v);
    if (v instanceof Integer) return tagged.put("i").put(v);
    if (v instanceof Long) return tagged.put("l").put(v);
    if (v instanceof Short) return tagged.put("h").put(((Short) v).intValue());
    if (v instanceof Byte) return tagged.put("y").put(((Byte) v).intValue());
    if (v instanceof Boolean) return tagged.put("z").put(v);
    if (v instanceof Float) return tagged.put("f").put(real((Float) v));
    if (v instanceof Double) return tagged.put("d").put(real((Double) v));
    if (v instanceof byte[]) {
      return tagged.put("b").put(Base64.getEncoder().encodeToString((byte[]) v));
    }
    throw new IllegalArgumentException("value " + key + " of " + v.getClass() + " cannot cross");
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
    if (v instanceof Short) return tagged.put("h").put(((Short) v).intValue());
    if (v instanceof Byte) return tagged.put("y").put(((Byte) v).intValue());
    if (v instanceof Boolean) return tagged.put("z").put(v);
    if (v instanceof Float) return tagged.put("f").put(real((Float) v));
    if (v instanceof Double) return tagged.put("d").put(real((Double) v));
    if (v instanceof CharSequence) return tagged.put("c").put(v.toString());
    if (v instanceof Size) {
      Size size = (Size) v;
      return tagged.put("size").put(new JSONArray().put(size.getWidth()).put(size.getHeight()));
    }
    if (v instanceof SizeF) {
      SizeF size = (SizeF) v;
      return tagged
          .put("sizeF")
          .put(new JSONArray().put(real(size.getWidth())).put(real(size.getHeight())));
    }
    if (v instanceof CharSequence[] && !(v instanceof String[])) {
      JSONArray texts = new JSONArray();
      for (CharSequence text : (CharSequence[]) v) texts.put(text == null ? JSONObject.NULL : text.toString());
      return tagged.put("c[]").put(texts);
    }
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
      for (float x : (float[]) v) array.put(real(x));
      return tagged.put("f[]").put(array);
    }
    if (v instanceof double[]) {
      JSONArray array = new JSONArray();
      for (double x : (double[]) v) array.put(real(x));
      return tagged.put("d[]").put(array);
    }
    if (v instanceof ArrayList && allOf((List<?>) v, String.class)) {
      return tagged.put("sl").put(new JSONArray((List<?>) v));
    }
    if (v instanceof ArrayList && allOf((List<?>) v, CharSequence.class)) {
      JSONArray texts = new JSONArray();
      for (Object text : (List<?>) v) texts.put(text.toString());
      return tagged.put("cl").put(texts);
    }
    if (v instanceof ArrayList && allOf((List<?>) v, Integer.class)) {
      return tagged.put("il").put(new JSONArray((List<?>) v));
    }
    if (v instanceof Parcelable[]) {
      JSONArray elements = new JSONArray();
      for (Parcelable element : (Parcelable[]) v) elements.put(element(element));
      return tagged.put("p[]").put(elements);
    }
    if (v instanceof ArrayList && parcelables((List<?>) v)) {
      JSONArray elements = new JSONArray();
      for (Object element : (List<?>) v) elements.put(element((Parcelable) element));
      return tagged.put("pl").put(elements);
    }
    if (v instanceof SparseArray) {
      SparseArray<?> sparse = (SparseArray<?>) v;
      JSONArray entries = new JSONArray();
      for (int i = 0; i < sparse.size(); i++) {
        Object element = sparse.valueAt(i);
        if (element != null && !(element instanceof Parcelable)) {
          throw new IllegalArgumentException("extra " + key + " holds a " + element.getClass());
        }
        entries.put(new JSONArray().put(sparse.keyAt(i)).put(element((Parcelable) element)));
      }
      return tagged.put("sparse").put(entries);
    }
    if (v instanceof Uri) return tagged.put("u").put(v.toString());
    if (v instanceof Bundle) return tagged.put("bundle").put(bundle((Bundle) v));
    if (v instanceof Intent) return tagged.put("intent").put(intent((Intent) v));
    if (v instanceof IBinder) return tagged.put("binder").put(BinderParcels.ref((IBinder) v));
    if (v instanceof Parcelable) {
      JSONObject described = null;
      try {
        described = parcelable((Parcelable) v);
      } catch (IllegalArgumentException noBinderWireForm) {
        // A file descriptor in it: marshalled below.
      }
      if (described != null) return tagged.put("parcelable").put(described);
    }
    // Anything else: the one-entry bundle that holds it, marshalled.
    Bundle one = new Bundle();
    if (v instanceof Parcelable) one.putParcelable(key, (Parcelable) v);
    else if (v instanceof java.io.Serializable) one.putSerializable(key, (java.io.Serializable) v);
    else throw new IllegalArgumentException("extra " + key + " of " + v.getClass() + " cannot cross");
    return tagged.put("parcel").put(Parcels.encode(one));
  }

  /**
   * [d] for JSON, which has no NaN or infinities: those as their {@code Double.toString}, {@code
   * "NaN"}, {@code "Infinity"} or {@code "-Infinity"}, as binder-wire/1 writes them.
   */
  private static Object real(double d) {
    return Double.isNaN(d) || Double.isInfinite(d) ? Double.toString(d) : d;
  }

  /** A float or double {@link #real} wrote. */
  private static double realOf(Object value) {
    if (value instanceof Number) return ((Number) value).doubleValue();
    switch (String.valueOf(value)) {
      case "NaN":
        return Double.NaN;
      case "Infinity":
        return Double.POSITIVE_INFINITY;
      case "-Infinity":
        return Double.NEGATIVE_INFINITY;
      default:
        throw new IllegalArgumentException("not a number: " + value);
    }
  }

  private static boolean allOf(List<?> list, Class<?> type) {
    for (Object item : list) if (!type.isInstance(item)) return false;
    return true;
  }

  private static boolean parcelables(List<?> list) {
    for (Object item : list) if (item != null && !(item instanceof Parcelable)) return false;
    return true;
  }

  /** One element of a parcelable array, list or sparse array: a tagged value like any extra. */
  private static JSONArray element(Parcelable element) throws JSONException {
    Bundle one = new Bundle();
    one.putParcelable("e", element);
    return value(one, "e");
  }

  @SuppressWarnings("deprecation") // Bundle.getParcelable: the element of whatever class it is
  private static Parcelable element(String key, Object tagged) {
    if (!(tagged instanceof JSONArray) || ((JSONArray) tagged).length() != 2) {
      throw new IllegalArgumentException("an element of extra " + key + " is not [tag, value]");
    }
    Bundle one = new Bundle();
    put(one, "e", ((JSONArray) tagged).optString(0), ((JSONArray) tagged).opt(1));
    Object element = one.get("e");
    if (element != null && !(element instanceof Parcelable)) {
      throw new IllegalArgumentException("an element of extra " + key + " is not parcelable");
    }
    return (Parcelable) element;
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
      case "h":
        bundle.putShort(key, ((Number) value).shortValue());
        return;
      case "y":
        bundle.putByte(key, ((Number) value).byteValue());
        return;
      case "z":
        bundle.putBoolean(key, (Boolean) value);
        return;
      case "f":
        bundle.putFloat(key, (float) realOf(value));
        return;
      case "d":
        bundle.putDouble(key, realOf(value));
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
          for (int i = 0; i < out.length; i++) out[i] = (float) realOf(array.opt(i));
          bundle.putFloatArray(key, out);
          return;
        }
      case "d[]":
        {
          JSONArray array = (JSONArray) value;
          double[] out = new double[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = realOf(array.opt(i));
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
      case "p[]":
        {
          JSONArray array = (JSONArray) value;
          Parcelable[] out = new Parcelable[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = element(key, array.opt(i));
          bundle.putParcelableArray(key, out);
          return;
        }
      case "pl":
        {
          JSONArray array = (JSONArray) value;
          ArrayList<Parcelable> out = new ArrayList<>();
          for (int i = 0; i < array.length(); i++) out.add(element(key, array.opt(i)));
          bundle.putParcelableArrayList(key, out);
          return;
        }
      case "sparse":
        {
          JSONArray array = (JSONArray) value;
          SparseArray<Parcelable> out = new SparseArray<>();
          for (int i = 0; i < array.length(); i++) {
            JSONArray entry = array.optJSONArray(i);
            if (entry == null || entry.length() != 2) {
              throw new IllegalArgumentException("an entry of extra " + key + " is not [key, value]");
            }
            out.put(entry.optInt(0), element(key, entry.opt(1)));
          }
          bundle.putSparseParcelableArray(key, out);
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
      case "binder":
        bundle.putBinder(key, BinderParcels.binder((JSONObject) value));
        return;
      case "parcelable":
        try {
          bundle.putParcelable(key, parcelable((JSONObject) value));
        } catch (IllegalArgumentException noSuchClass) {
          // A class the sender has and this app does not: Android unparcels an extra only when it
          // is read, so the rest of the intent still arrives. This extra is left out.
          System.err.println("android-values: extra " + key + " dropped: " + noSuchClass.getMessage());
        }
        return;
      case "size":
        {
          JSONArray size = (JSONArray) value;
          bundle.putSize(key, new Size(size.optInt(0), size.optInt(1)));
          return;
        }
      case "sizeF":
        {
          JSONArray size = (JSONArray) value;
          bundle.putSizeF(key, new SizeF((float) realOf(size.opt(0)), (float) realOf(size.opt(1))));
          return;
        }
      case "c[]":
        {
          JSONArray array = (JSONArray) value;
          CharSequence[] out = new CharSequence[array.length()];
          for (int i = 0; i < out.length; i++) out[i] = array.isNull(i) ? null : array.optString(i);
          bundle.putCharSequenceArray(key, out);
          return;
        }
      case "cl":
        {
          JSONArray array = (JSONArray) value;
          ArrayList<CharSequence> out = new ArrayList<>();
          for (int i = 0; i < array.length(); i++) out.add(array.optString(i));
          bundle.putCharSequenceArrayList(key, out);
          return;
        }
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
