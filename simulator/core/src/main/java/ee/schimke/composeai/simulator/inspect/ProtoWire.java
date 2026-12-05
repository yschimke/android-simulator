package ee.schimke.composeai.simulator.inspect;

import java.io.ByteArrayOutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Zero-dependency Protobuf wire-format decoder and lossless editor for Jetpack Proto DataStore
 * ({@code files/datastore/*.pb}) files.
 *
 * <p>Decodes arbitrary protobuf messages without a {@code .proto} schema into structured JSON
 * (recursively decoding nested messages, printable UTF-8 strings, varints, fixed32/float, and
 * fixed64/double), and supports editing or removing fields by field number or dot-path (e.g. {@code
 * "3"} or {@code "2.1"}) while preserving untouched fields byte-for-byte.
 */
public final class ProtoWire {

  public static final int WIRE_VARINT = 0;
  public static final int WIRE_FIXED64 = 1;
  public static final int WIRE_LENGTH_DELIMITED = 2;
  public static final int WIRE_FIXED32 = 5;

  private static final int MAX_DEPTH = 16;

  private ProtoWire() {}

  /** One lossless wire-level protobuf field entry. */
  public record Field(int number, int wireType, long rawNumber, byte[] rawBytes) {}

  /**
   * Decodes {@code data} into wire-level {@link Field}s, or throws {@link IllegalArgumentException}
   * if {@code data} is not valid protobuf wire format.
   */
  public static List<Field> decode(byte[] data) {
    List<Field> fields = new ArrayList<>();
    int pos = 0;
    while (pos < data.length) {
      VarintResult tagRes = readVarintChecked(data, pos);
      if (tagRes == null) throw new IllegalArgumentException("truncated varint tag at " + pos);
      long tag = tagRes.value;
      pos = tagRes.nextPos;
      int fieldNumber = (int) (tag >>> 3);
      int wireType = (int) (tag & 0x7);
      if (fieldNumber <= 0 || fieldNumber > 536_870_911) {
        throw new IllegalArgumentException("invalid protobuf field number " + fieldNumber);
      }
      switch (wireType) {
        case WIRE_VARINT -> {
          VarintResult v = readVarintChecked(data, pos);
          if (v == null) throw new IllegalArgumentException("truncated varint at " + pos);
          pos = v.nextPos;
          fields.add(new Field(fieldNumber, WIRE_VARINT, v.value, null));
        }
        case WIRE_FIXED64 -> {
          if (pos + 8 > data.length) {
            throw new IllegalArgumentException("truncated fixed64 at " + pos);
          }
          long v = ByteBuffer.wrap(data, pos, 8).order(ByteOrder.LITTLE_ENDIAN).getLong();
          pos += 8;
          fields.add(new Field(fieldNumber, WIRE_FIXED64, v, null));
        }
        case WIRE_LENGTH_DELIMITED -> {
          VarintResult lenRes = readVarintChecked(data, pos);
          if (lenRes == null || lenRes.value < 0 || lenRes.value > data.length - lenRes.nextPos) {
            throw new IllegalArgumentException("invalid length-delimited field at " + pos);
          }
          int len = (int) lenRes.value;
          pos = lenRes.nextPos;
          byte[] slice = Arrays.copyOfRange(data, pos, pos + len);
          pos += len;
          fields.add(new Field(fieldNumber, WIRE_LENGTH_DELIMITED, 0L, slice));
        }
        case WIRE_FIXED32 -> {
          if (pos + 4 > data.length) {
            throw new IllegalArgumentException("truncated fixed32 at " + pos);
          }
          int v = ByteBuffer.wrap(data, pos, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
          pos += 4;
          fields.add(new Field(fieldNumber, WIRE_FIXED32, v & 0xFFFFFFFFL, null));
        }
        default -> throw new IllegalArgumentException("unsupported wire type " + wireType);
      }
    }
    return fields;
  }

  /** Re-encodes {@code fields} back into protobuf wire format. */
  public static byte[] encode(List<Field> fields) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    for (Field f : fields) {
      writeVarint(out, ((long) f.number << 3) | (f.wireType & 0x7));
      switch (f.wireType) {
        case WIRE_VARINT -> writeVarint(out, f.rawNumber);
        case WIRE_FIXED64 -> {
          ByteBuffer b = ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN);
          b.putLong(f.rawNumber);
          out.writeBytes(b.array());
        }
        case WIRE_LENGTH_DELIMITED -> {
          byte[] bytes = f.rawBytes == null ? new byte[0] : f.rawBytes;
          writeVarint(out, bytes.length);
          out.writeBytes(bytes);
        }
        case WIRE_FIXED32 -> {
          ByteBuffer b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN);
          b.putInt((int) f.rawNumber);
          out.writeBytes(b.array());
        }
        default -> throw new IllegalArgumentException("unsupported wire type " + f.wireType);
      }
    }
    return out.toByteArray();
  }

  /**
   * Decodes {@code data} into a human- and agent-friendly JSON object with {@code fields} (in wire
   * order) and {@code byField} (grouped by field number). If {@code data} is not valid protobuf
   * wire format, returns {@code valid: false} with {@code base64}.
   */
  public static JSONObject decodeToJson(byte[] data) throws JSONException {
    return decodeToJson(data, 0);
  }

  private static JSONObject decodeToJson(byte[] data, int depth) throws JSONException {
    JSONObject out = new JSONObject();
    out.put("size", data.length);
    List<Field> fields;
    try {
      fields = decode(data);
    } catch (IllegalArgumentException e) {
      out.put("valid", false);
      out.put("error", e.getMessage());
      out.put("base64", Base64.getEncoder().encodeToString(data));
      return out;
    }
    out.put("valid", true);
    JSONArray list = new JSONArray();
    JSONObject byField = new JSONObject();
    for (Field f : fields) {
      JSONObject entry = fieldToJson(f, depth);
      list.put(entry);
      String key = String.valueOf(f.number);
      if (!byField.has(key)) {
        byField.put(key, entry);
      } else {
        Object existing = byField.get(key);
        if (existing instanceof JSONArray arr) {
          arr.put(entry);
        } else {
          JSONArray arr = new JSONArray();
          arr.put(existing);
          arr.put(entry);
          byField.put(key, arr);
        }
      }
    }
    out.put("fields", list);
    out.put("byField", byField);
    return out;
  }

  private static JSONObject fieldToJson(Field f, int depth) throws JSONException {
    JSONObject o = new JSONObject();
    o.put("field", f.number);
    switch (f.wireType) {
      case WIRE_VARINT -> {
        o.put("wireType", "varint");
        o.put("value", f.rawNumber);
        if (f.rawNumber == 0L || f.rawNumber == 1L) {
          o.put("bool", f.rawNumber == 1L);
        }
        long zigzag = (f.rawNumber >>> 1) ^ -(f.rawNumber & 1L);
        if (zigzag != f.rawNumber) {
          o.put("sint64", zigzag);
        }
      }
      case WIRE_FIXED64 -> {
        o.put("wireType", "fixed64");
        o.put("value", f.rawNumber);
        double d = Double.longBitsToDouble(f.rawNumber);
        if (Double.isFinite(d)) o.put("double", d);
      }
      case WIRE_FIXED32 -> {
        o.put("wireType", "fixed32");
        int bits = (int) f.rawNumber;
        o.put("value", bits);
        float fl = Float.intBitsToFloat(bits);
        if (Float.isFinite(fl)) o.put("float", fl);
      }
      case WIRE_LENGTH_DELIMITED -> {
        o.put("wireType", "lengthDelimited");
        byte[] bytes = f.rawBytes == null ? new byte[0] : f.rawBytes;
        o.put("bytesLength", bytes.length);
        String text = printableUtf8(bytes);
        JSONObject nested = depth < MAX_DEPTH ? tryDecodeNestedMessage(bytes, depth + 1) : null;
        if (text != null) {
          o.put("string", text);
        }
        if (nested != null && (text == null || looksStructured(nested))) {
          o.put("message", nested);
        }
        if (text == null && nested == null) {
          o.put("base64", Base64.getEncoder().encodeToString(bytes));
        }
      }
      default -> o.put("wireType", "unknown(" + f.wireType + ")");
    }
    return o;
  }

  /**
   * Attempts to decode {@code bytes} as a nested protobuf message. Rejects empty buffers or
   * messages with implausible field numbers so random binary/text blobs don't false-positive.
   */
  private static JSONObject tryDecodeNestedMessage(byte[] bytes, int depth) throws JSONException {
    if (bytes.length < 2) return null;
    List<Field> fields;
    try {
      fields = decode(bytes);
    } catch (IllegalArgumentException e) {
      return null;
    }
    if (fields.isEmpty()) return null;
    for (Field f : fields) {
      // Heuristic: real schema field numbers are overwhelmingly <= 10000.
      if (f.number > 10_000) return null;
    }
    return decodeToJson(bytes, depth);
  }

  /**
   * When a length-delimited payload is both printable UTF-8 and valid wire bytes, only treat it as
   * a nested message if it has multiple fields or contains a nested length-delimited field.
   */
  private static boolean looksStructured(JSONObject nested) {
    JSONArray arr = nested.optJSONArray("fields");
    if (arr == null || arr.length() == 0) return false;
    if (arr.length() >= 2) return true;
    JSONObject only = arr.optJSONObject(0);
    return only != null && "lengthDelimited".equals(only.optString("wireType"));
  }

  /** Returns {@code bytes} as UTF-8 if valid and printable (no control chars except whitespace). */
  static String printableUtf8(byte[] bytes) {
    if (bytes.length == 0) return "";
    try {
      String s =
          StandardCharsets.UTF_8
              .newDecoder()
              .onMalformedInput(CodingErrorAction.REPORT)
              .onUnmappableCharacter(CodingErrorAction.REPORT)
              .decode(ByteBuffer.wrap(bytes))
              .toString();
      for (int i = 0; i < s.length(); i++) {
        char c = s.charAt(i);
        if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') return null;
        if (c == 0x7F) return null;
      }
      return s;
    } catch (CharacterCodingException e) {
      return null;
    }
  }

  /**
   * Sets a field by field number or dot-path (e.g. {@code "3"} or {@code "2.1"}) in {@code data},
   * replacing any existing occurrences of that field while keeping all other fields byte-for-byte.
   */
  public static byte[] setFieldPath(byte[] data, String fieldPath, Object value, String type) {
    int[] path = parseFieldPath(fieldPath);
    return setFieldPathRecursive(data == null ? new byte[0] : data, path, 0, value, type);
  }

  /** Removes all occurrences of the field at {@code fieldPath} (e.g. {@code "3"} or {@code "2.1"}). */
  public static byte[] removeFieldPath(byte[] data, String fieldPath) {
    int[] path = parseFieldPath(fieldPath);
    return removeFieldPathRecursive(data == null ? new byte[0] : data, path, 0);
  }

  private static byte[] setFieldPathRecursive(
      byte[] data, int[] path, int index, Object value, String type) {
    List<Field> fields = data.length == 0 ? new ArrayList<>() : new ArrayList<>(decode(data));
    int targetField = path[index];
    if (index == path.length - 1) {
      Field replacement = buildField(targetField, value, type);
      List<Field> updated = new ArrayList<>(fields.size() + 1);
      boolean inserted = false;
      for (Field f : fields) {
        if (f.number == targetField) {
          if (!inserted) {
            updated.add(replacement);
            inserted = true;
          }
        } else {
          updated.add(f);
        }
      }
      if (!inserted) updated.add(replacement);
      return encode(updated);
    }

    // Intermediate nested message segment: update first matching length-delimited field, or create one.
    List<Field> updated = new ArrayList<>(fields.size() + 1);
    boolean found = false;
    for (Field f : fields) {
      if (!found && f.number == targetField && f.wireType == WIRE_LENGTH_DELIMITED) {
        byte[] nested = setFieldPathRecursive(f.rawBytes, path, index + 1, value, type);
        updated.add(new Field(targetField, WIRE_LENGTH_DELIMITED, 0L, nested));
        found = true;
      } else {
        updated.add(f);
      }
    }
    if (!found) {
      byte[] nested = setFieldPathRecursive(new byte[0], path, index + 1, value, type);
      updated.add(new Field(targetField, WIRE_LENGTH_DELIMITED, 0L, nested));
    }
    return encode(updated);
  }

  private static byte[] removeFieldPathRecursive(byte[] data, int[] path, int index) {
    if (data.length == 0) return data;
    List<Field> fields = decode(data);
    int targetField = path[index];
    List<Field> updated = new ArrayList<>(fields.size());
    if (index == path.length - 1) {
      for (Field f : fields) {
        if (f.number != targetField) updated.add(f);
      }
      return encode(updated);
    }
    for (Field f : fields) {
      if (f.number == targetField && f.wireType == WIRE_LENGTH_DELIMITED) {
        byte[] nested = removeFieldPathRecursive(f.rawBytes, path, index + 1);
        updated.add(new Field(targetField, WIRE_LENGTH_DELIMITED, 0L, nested));
      } else {
        updated.add(f);
      }
    }
    return encode(updated);
  }

  private static Field buildField(int fieldNumber, Object value, String explicitType) {
    String t = explicitType == null ? "" : explicitType.trim().toLowerCase(Locale.ROOT);
    if ("bool".equals(t) || "boolean".equals(t) || (t.isEmpty() && value instanceof Boolean)) {
      boolean b =
          value instanceof Boolean bv ? bv : Boolean.parseBoolean(String.valueOf(value).trim());
      return new Field(fieldNumber, WIRE_VARINT, b ? 1L : 0L, null);
    }
    if ("sint32".equals(t) || "sint64".equals(t)) {
      long v =
          value instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(value).trim());
      long zigzag = (v << 1) ^ (v >> 63);
      return new Field(fieldNumber, WIRE_VARINT, zigzag, null);
    }
    if ("varint".equals(t)
        || "int".equals(t)
        || "int32".equals(t)
        || "int64".equals(t)
        || "uint32".equals(t)
        || "uint64".equals(t)
        || "long".equals(t)
        || (t.isEmpty() && (value instanceof Integer || value instanceof Long))) {
      long v =
          value instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(value).trim());
      return new Field(fieldNumber, WIRE_VARINT, v, null);
    }
    if ("float".equals(t) || (t.isEmpty() && value instanceof Float)) {
      float f =
          value instanceof Number n
              ? n.floatValue()
              : Float.parseFloat(String.valueOf(value).trim());
      return new Field(fieldNumber, WIRE_FIXED32, Float.floatToRawIntBits(f) & 0xFFFFFFFFL, null);
    }
    if ("fixed32".equals(t) || "sfixed32".equals(t)) {
      int v =
          value instanceof Number n ? n.intValue() : Integer.parseInt(String.valueOf(value).trim());
      return new Field(fieldNumber, WIRE_FIXED32, v & 0xFFFFFFFFL, null);
    }
    if ("double".equals(t) || (t.isEmpty() && value instanceof Double)) {
      double d =
          value instanceof Number n
              ? n.doubleValue()
              : Double.parseDouble(String.valueOf(value).trim());
      return new Field(fieldNumber, WIRE_FIXED64, Double.doubleToRawLongBits(d), null);
    }
    if ("fixed64".equals(t) || "sfixed64".equals(t)) {
      long v =
          value instanceof Number n ? n.longValue() : Long.parseLong(String.valueOf(value).trim());
      return new Field(fieldNumber, WIRE_FIXED64, v, null);
    }
    if ("bytes".equals(t) || "base64".equals(t) || "message".equals(t)) {
      byte[] raw = Base64.getDecoder().decode(String.valueOf(value).trim());
      return new Field(fieldNumber, WIRE_LENGTH_DELIMITED, 0L, raw);
    }
    // Default: UTF-8 string
    byte[] raw = String.valueOf(value).getBytes(StandardCharsets.UTF_8);
    return new Field(fieldNumber, WIRE_LENGTH_DELIMITED, 0L, raw);
  }

  private static int[] parseFieldPath(String fieldPath) {
    if (fieldPath == null || fieldPath.isBlank()) {
      throw new IllegalArgumentException("field path is required (e.g. \"3\" or \"2.1\")");
    }
    String[] parts = fieldPath.trim().split("\\.");
    int[] out = new int[parts.length];
    for (int i = 0; i < parts.length; i++) {
      int num = Integer.parseInt(parts[i].trim());
      if (num <= 0 || num > 536_870_911) {
        throw new IllegalArgumentException("invalid protobuf field number: " + num);
      }
      out[i] = num;
    }
    return out;
  }

  private record VarintResult(long value, int nextPos) {}

  private static VarintResult readVarintChecked(byte[] data, int pos) {
    long result = 0;
    int shift = 0;
    while (pos < data.length && shift < 64) {
      int b = data[pos++] & 0xFF;
      result |= (long) (b & 0x7F) << shift;
      if ((b & 0x80) == 0) return new VarintResult(result, pos);
      shift += 7;
    }
    return null;
  }

  private static void writeVarint(ByteArrayOutputStream out, long value) {
    long v = value;
    while ((v & ~0x7FL) != 0) {
      out.write((int) ((v & 0x7F) | 0x80));
      v >>>= 7;
    }
    out.write((int) v);
  }
}
