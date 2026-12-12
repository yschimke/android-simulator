package ee.schimke.composeai.simulator.inspect;

import java.io.File;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.CharacterCodingException;
import java.nio.charset.CodingErrorAction;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * Tencent MMKV's stores, read from their files: the key-value store React Native apps keep their
 * state in through {@code react-native-mmkv} (and NitroMmkv). Read-only: MMKV's own native code
 * has the file mapped, so a write from outside would race it.
 *
 * <p>A store is the file {@code files/mmkv/<id>}: four bytes, then the data as MMKV's MiniPBCoder
 * writes it, a varint (the item count's placeholder) and then each key as a length-prefixed UTF-8
 * string and each value as length-prefixed bytes. MMKV appends, so a later item replaces an earlier
 * one with its key, and an empty value removes it. How much of the file is data is in its meta file
 * {@code <id>.crc} ({@code MMKVMetaInfo}: from version 3, the little-endian {@code uint32} at byte
 * 28, and the file's own first four bytes are left 0); an older store has it in those four bytes.
 * With the meta's key-expiry flag set (version 4, the {@code uint64} at byte 104), each value ends
 * in its four-byte expiry time.
 *
 * <p>The file keeps no types: a value is the bytes the app encoded. Each is shown as what it most
 * likely is: text (a length-prefixed string, as {@code encode(String)} writes it), a boolean (one
 * byte, 0 or 1), a double (eight bytes, as {@code react-native-mmkv} writes every number), an
 * integer (a varint), else bytes. An encrypted store reads as unreadable.
 */
public final class MmkvFiles {

  private MmkvFiles() {}

  /** The directory MMKV keeps its stores in by default. */
  public static File dir(File filesDir) {
    return new File(filesDir, "mmkv");
  }

  /** Each store's id, sorted: the files in [dir] that are not a {@code .crc}. */
  public static List<String> names(File dir) {
    File[] files = dir.listFiles();
    if (files == null) return Collections.emptyList();
    List<String> out = new ArrayList<>();
    for (File f : files) {
      String n = f.getName();
      if (f.isFile() && !n.endsWith(".crc") && !n.startsWith(".")) out.add(n);
    }
    Collections.sort(out);
    return out;
  }

  /** Store [name] in [dir], as {@code {"name", "store":"mmkv", "entries":{key:{type,value}}}}. */
  public static JSONObject read(File dir, String name) throws IOException, JSONException {
    if (name.isEmpty() || name.contains("/") || name.startsWith(".")) {
      throw new IllegalArgumentException("not an MMKV store: " + name);
    }
    File file = new File(dir, name);
    if (!file.isFile()) {
      throw new IllegalArgumentException(
          "no MMKV store '" + name + "' (have: " + String.join(", ", names(dir)) + ")");
    }
    JSONObject out = new JSONObject().put("name", name).put("store", "mmkv").put("readOnly", true);
    Map<String, byte[]> items;
    File meta = new File(dir, name + ".crc");
    try {
      items =
          decode(
              Files.readAllBytes(file.toPath()),
              meta.isFile() ? Files.readAllBytes(meta.toPath()) : null);
    } catch (IllegalArgumentException e) {
      return out.put("entries", new JSONObject())
          .put("unreadable", "not a plain MMKV store (encrypted?): " + e.getMessage());
    }
    JSONObject entries = new JSONObject();
    for (Map.Entry<String, byte[]> e : items.entrySet()) entries.put(e.getKey(), value(e.getValue()));
    return out.put("entries", entries);
  }

  /** {@code MMKVMetaInfo}'s version from which it holds the data's size. */
  private static final int META_VERSION_ACTUAL_SIZE = 3;

  /** {@code MMKVMetaInfo}'s version from which it holds flags. */
  private static final int META_VERSION_FLAGS = 4;

  /**
   * Where {@code MMKVMetaInfo} keeps its flags: after its CRC, version, sequence, 16-byte IV, data
   * size (byte 28) and last-confirmed info (two {@code uint32}s and 16 reserved, bytes 32 to 103).
   */
  private static final int META_FLAGS = 104;

  /** The meta's flag for values that carry an expiry time ({@code EnableKeyExipre}). */
  private static final long FLAG_KEY_EXPIRE = 1;

  /**
   * The store's items, each key's latest value without its expiry time, in the order first
   * written. [meta] is its {@code .crc} file, or null.
   */
  static Map<String, byte[]> decode(byte[] file, byte[] meta) {
    return decode(file, meta, System.currentTimeMillis() / 1000);
  }

  /**
   * As {@link #decode(byte[], byte[])}, at [nowSeconds]: a key whose latest value has expired is
   * absent, as MMKV treats it, so neither it nor an earlier value of the key is reported.
   */
  static Map<String, byte[]> decode(byte[] file, byte[] meta, long nowSeconds) {
    if (file.length < 4) throw new IllegalArgumentException("too short");
    ByteBuffer m = meta == null ? null : ByteBuffer.wrap(meta).order(ByteOrder.LITTLE_ENDIAN);
    int version = m != null && meta.length >= 32 ? m.getInt(4) : 0;
    int size =
        version >= META_VERSION_ACTUAL_SIZE
            ? m.getInt(28)
            : ByteBuffer.wrap(file, 0, 4).order(ByteOrder.LITTLE_ENDIAN).getInt();
    boolean expiring =
        version >= META_VERSION_FLAGS
            && meta.length >= META_FLAGS + 8
            && (m.getLong(META_FLAGS) & FLAG_KEY_EXPIRE) != 0;
    if (size < 0 || size > file.length - 4) throw new IllegalArgumentException("bad size " + size);
    Reader in = new Reader(file, 4, 4 + size);
    Map<String, byte[]> out = new LinkedHashMap<>();
    if (!in.done()) in.varint(); // MiniPBCoder's item-size placeholder.
    while (!in.done()) {
      String key = utf8(in.bytes());
      byte[] value = in.bytes();
      if (expiring && value.length >= 4) {
        // A uint32 of seconds since the epoch; 0 never expires.
        long expires =
            Integer.toUnsignedLong(
                ByteBuffer.wrap(value, value.length - 4, 4)
                    .order(ByteOrder.LITTLE_ENDIAN)
                    .getInt());
        value = Arrays.copyOf(value, value.length - 4);
        if (expires != 0 && expires <= nowSeconds) value = new byte[0];
      }
      if (value.length == 0) out.remove(key);
      else out.put(key, value);
    }
    return out;
  }

  /** [bytes] as {@code {type, value}}, read as what MMKV most likely encoded. */
  static JSONObject value(byte[] bytes) throws JSONException {
    JSONObject out = new JSONObject();
    // A string: a varint length, then exactly that much UTF-8.
    Reader r = new Reader(bytes, 0, bytes.length);
    try {
      long n = r.varint();
      if (n > 0 && n == bytes.length - r.pos) {
        String text = utf8(Arrays.copyOfRange(bytes, r.pos, bytes.length));
        if (printable(text)) return out.put("type", "string").put("value", text);
      }
    } catch (IllegalArgumentException e) {
      // Not a string.
    }
    if (bytes.length == 1 && (bytes[0] == 0 || bytes[0] == 1)) {
      return out.put("type", "boolean").put("value", bytes[0] == 1);
    }
    if (bytes.length == 8) {
      double d = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getDouble();
      if (Double.isFinite(d)) return out.put("type", "double").put("value", d);
    }
    try {
      Reader v = new Reader(bytes, 0, bytes.length);
      long n = v.varint();
      if (v.done()) return out.put("type", "int").put("value", n);
    } catch (IllegalArgumentException e) {
      // Not a varint.
    }
    if (bytes.length == 4) {
      float f = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).getFloat();
      if (Float.isFinite(f)) return out.put("type", "float").put("value", (double) f);
    }
    return out.put("type", "bytes").put("value", Base64.getEncoder().encodeToString(bytes));
  }

  private static boolean printable(String s) {
    for (int i = 0; i < s.length(); i++) {
      char c = s.charAt(i);
      if (c < 0x20 && c != '\n' && c != '\r' && c != '\t') return false;
    }
    return true;
  }

  private static String utf8(byte[] bytes) {
    try {
      return StandardCharsets.UTF_8
          .newDecoder()
          .onMalformedInput(CodingErrorAction.REPORT)
          .onUnmappableCharacter(CodingErrorAction.REPORT)
          .decode(ByteBuffer.wrap(bytes))
          .toString();
    } catch (CharacterCodingException e) {
      throw new IllegalArgumentException("not UTF-8");
    }
  }

  private static final class Reader {
    final byte[] b;
    int pos;
    final int end;

    Reader(byte[] b, int pos, int end) {
      this.b = b;
      this.pos = pos;
      this.end = end;
    }

    boolean done() {
      return pos >= end;
    }

    long varint() {
      long out = 0;
      for (int shift = 0; shift < 64; shift += 7) {
        if (pos >= end) throw new IllegalArgumentException("truncated varint");
        int x = b[pos++] & 0xff;
        out |= (long) (x & 0x7f) << shift;
        if ((x & 0x80) == 0) return out;
      }
      throw new IllegalArgumentException("varint too long");
    }

    byte[] bytes() {
      long n = varint();
      if (n < 0 || n > end - pos) throw new IllegalArgumentException("bad length " + n);
      byte[] out = Arrays.copyOfRange(b, pos, pos + (int) n);
      pos += (int) n;
      return out;
    }
  }
}
