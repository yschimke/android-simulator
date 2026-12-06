package ee.schimke.composeai.simulator;

import android.os.IBinder;
import android.os.Parcel;
import java.util.Base64;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * A {@link Parcel} as {@code binder-wire/1}'s typed items, the form the device's world ({@code
 * :simulator-world}, {@code WorldServices}) reads and writes: each value written into the parcel,
 * in order, as {@code ["i", 7]}, {@code ["l", 7]}, {@code ["f", 0.5]}, {@code ["d", 0.5]}, {@code
 * ["s", "x"]}, {@code ["b", "<base64>"]} (a byte array's bytes, after its length's {@code i}),
 * {@code ["o", {"owner", "life", "id"}]} (a binder, exported as {@link BinderParcels} exports one),
 * or {@code ["z", n]} (bytes never written). JSON has no NaN or infinities; those cross as strings.
 *
 * <p>Robolectric's parcel keeps each value as a typed item rather than as bytes, so the items are
 * read from it exactly as they were written, with no AIDL to say what they are. Unlike {@link
 * Parcel#marshall()}, which is Java serialization only a JVM reads, this form needs no Android and
 * no JVM to read: the world is plain Kotlin, and could be anything else.
 */
final class ParcelItems {

  /** Robolectric's size of a binder item; a null one is told from a null string by it. */
  private static final int BINDER_SIZE = 20;

  private ParcelItems() {}

  /** Whether [owner], a node on the device bus, speaks typed items rather than marshalled bytes. */
  static boolean speaks(String owner) {
    return WorldServices.SYSTEM.equals(owner);
  }

  /** [parcel]'s items, from its start to its size; the parcel's position is left as it was. */
  static JSONArray encode(Parcel parcel) {
    Object[] items = BinderParcels.items(parcel);
    if (items == null) throw new IllegalStateException("not a Robolectric parcel");
    JSONArray out = new JSONArray();
    int size = parcel.dataSize();
    int position = 0;
    while (position < size) {
      Object item = position < items.length ? items[position] : null;
      if (item == null) {
        int start = position;
        while (position < size && (position >= items.length || items[position] == null)) {
          position++;
        }
        out.put(pair("z", position - start));
        continue;
      }
      Object value = ReflectionHelpers.getField(item, "value");
      int sizeBytes = ReflectionHelpers.getField(item, "sizeBytes");
      out.put(encode(value, sizeBytes));
      position += Math.max(sizeBytes, 1);
    }
    return out;
  }

  private static JSONArray encode(Object value, int sizeBytes) {
    if (value == null) return pair(sizeBytes == BINDER_SIZE ? "o" : "s", JSONObject.NULL);
    if (value instanceof Integer) return pair("i", value);
    if (value instanceof Long) return pair("l", value);
    if (value instanceof Float) return pair("f", number(((Float) value).doubleValue()));
    if (value instanceof Double) return pair("d", number((Double) value));
    if (value instanceof String) return pair("s", value);
    if (value instanceof byte[]) {
      return pair("b", Base64.getEncoder().encodeToString((byte[]) value));
    }
    if (value instanceof IBinder) return pair("o", BinderParcels.ref((IBinder) value));
    throw new IllegalArgumentException(
        "a parcel item of " + value.getClass().getName() + " has no binder-wire form");
  }

  /** Writes [items] into [parcel], then rewinds it to its start for reading. */
  static void decode(Parcel parcel, JSONArray items) throws JSONException {
    for (int i = 0; i < items.length(); i++) {
      JSONArray item = items.getJSONArray(i);
      String tag = item.getString(0);
      Object value = item.opt(1);
      switch (tag) {
        case "i":
          parcel.writeInt(item.getInt(1));
          break;
        case "l":
          parcel.writeLong(item.getLong(1));
          break;
        case "f":
          parcel.writeFloat((float) number(value));
          break;
        case "d":
          parcel.writeDouble(number(value));
          break;
        case "s":
          parcel.writeString(value == null || value == JSONObject.NULL ? null : (String) value);
          break;
        case "b":
          writeBytes(parcel, Base64.getDecoder().decode(item.getString(1)));
          break;
        case "o":
          parcel.writeStrongBinder(
              value instanceof JSONObject ? BinderParcels.binder((JSONObject) value) : null);
          break;
        case "z":
          for (int n = item.getInt(1); n > 0; n -= 4) parcel.writeInt(0);
          break;
        default:
          throw new JSONException("unknown parcel item " + tag);
      }
    }
    parcel.setDataPosition(0);
  }

  /**
   * A byte array's bytes alone, the item {@code writeByteArray} puts after its length (which came
   * before as its own {@code i} item).
   */
  private static void writeBytes(Parcel parcel, byte[] bytes) {
    Object buffer = BinderParcels.buffer(parcel);
    ReflectionHelpers.callInstanceMethod(
        buffer,
        "writeValue",
        ClassParameter.from(int.class, (bytes.length + 3) & ~3),
        ClassParameter.from(Object.class, bytes));
  }

  private static JSONArray pair(String tag, Object value) {
    return new JSONArray().put(tag).put(value);
  }

  private static Object number(double value) {
    return Double.isNaN(value) || Double.isInfinite(value) ? Double.toString(value) : value;
  }

  private static double number(Object value) {
    if (value instanceof Number) return ((Number) value).doubleValue();
    return Double.parseDouble(String.valueOf(value));
  }
}
