package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class MmkvFilesTest {

  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  /** A store as MMKV writes one: its size, the item-size placeholder, then key, value, … */
  private static byte[] store(Object... keysAndValues) {
    ByteArrayOutputStream data = new ByteArrayOutputStream();
    varint(data, 0x00ffffff);
    for (int i = 0; i < keysAndValues.length; i += 2) {
      bytes(data, ((String) keysAndValues[i]).getBytes(StandardCharsets.UTF_8));
      bytes(data, (byte[]) keysAndValues[i + 1]);
    }
    byte[] body = data.toByteArray();
    ByteBuffer out = ByteBuffer.allocate(4 + body.length + 16).order(ByteOrder.LITTLE_ENDIAN);
    out.putInt(body.length).put(body); // and the mapped file's unused tail, zeros
    return out.array();
  }

  private static void varint(ByteArrayOutputStream out, long v) {
    while ((v & ~0x7fL) != 0) {
      out.write((int) ((v & 0x7f) | 0x80));
      v >>>= 7;
    }
    out.write((int) v);
  }

  private static void bytes(ByteArrayOutputStream out, byte[] b) {
    varint(out, b.length);
    out.write(b, 0, b.length);
  }

  private static byte[] string(String s) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    bytes(out, s.getBytes(StandardCharsets.UTF_8));
    return out.toByteArray();
  }

  private static byte[] dbl(double d) {
    return ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN).putDouble(d).array();
  }

  private static byte[] vint(long v) {
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    varint(out, v);
    return out.toByteArray();
  }

  @Test
  public void readsEachKeysLatestValueAsWhatItMostLikelyIs() throws Exception {
    byte[] file =
        store(
            "user.name", string("Ada"),
            "onboarded", new byte[] {1},
            "volume", dbl(0.75),
            "launches", vint(300),
            "user.name", string("Ada Lovelace"),
            "draft", string("gone"),
            "draft", new byte[0]);
    Map<String, byte[]> items = MmkvFiles.decode(file, null);
    assertEquals(List.of("user.name", "onboarded", "volume", "launches"), List.copyOf(items.keySet()));

    File dir = tmp.newFolder("mmkv");
    Files.write(new File(dir, "mmkv.default").toPath(), file);
    Files.write(new File(dir, "mmkv.default.crc").toPath(), new byte[] {0});
    assertEquals(List.of("mmkv.default"), MmkvFiles.names(dir));
    JSONObject entries = MmkvFiles.read(dir, "mmkv.default").getJSONObject("entries");
    assertEquals("string", entries.getJSONObject("user.name").getString("type"));
    assertEquals("Ada Lovelace", entries.getJSONObject("user.name").getString("value"));
    assertEquals(true, entries.getJSONObject("onboarded").getBoolean("value"));
    assertEquals("double", entries.getJSONObject("volume").getString("type"));
    assertEquals(0.75, entries.getJSONObject("volume").getDouble("value"), 0);
    assertEquals("int", entries.getJSONObject("launches").getString("type"));
    assertEquals(300, entries.getJSONObject("launches").getLong("value"));
    assertFalse(entries.has("draft"));
  }

  @Test
  public void aWholeNumberAsReactNativeMmkvWritesItIsADouble() throws Exception {
    assertEquals("double", MmkvFiles.value(dbl(42)).getString("type"));
    assertEquals(42.0, MmkvFiles.value(dbl(42)).getDouble("value"), 0);
    assertEquals(false, MmkvFiles.value(new byte[] {0}).getBoolean("value"));
  }

  @Test
  public void anEncryptedStoreReadsAsUnreadable() throws Exception {
    File dir = tmp.newFolder("mmkv");
    byte[] noise = new byte[64];
    new java.util.Random(7).nextBytes(noise);
    ByteBuffer.wrap(noise).order(ByteOrder.LITTLE_ENDIAN).putInt(60);
    Files.write(new File(dir, "secure").toPath(), noise);
    JSONObject out = MmkvFiles.read(dir, "secure");
    assertTrue(out.has("unreadable"));
  }

  @Test(expected = IllegalArgumentException.class)
  public void aPathIsNotAStore() throws Exception {
    MmkvFiles.read(tmp.newFolder("mmkv"), "../shared_prefs/x.xml");
  }

  /** A meta file ({@code .crc}) as MMKV writes one: version 4, the data's size, the flags. */
  private static byte[] meta(int size, long flags) {
    return ByteBuffer.allocate(4096)
        .order(ByteOrder.LITTLE_ENDIAN)
        .putInt(0, 0x67eeb89d)
        .putInt(4, 4)
        .putInt(8, 1)
        .putInt(28, size)
        .putLong(104, flags) // MMKVMetaInfo.m_flags
        .array();
  }

  @Test
  public void aCurrentStoreHasItsSizeInItsMetaFile() throws Exception {
    byte[] file = store("IS_ONBOARDED", new byte[] {1}, "THEME_MODE", string("dark"));
    int size = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
    ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).putInt(0, 0); // as MMKV leaves it
    assertTrue(MmkvFiles.decode(file, null).isEmpty());
    File dir = tmp.newFolder("mmkv");
    Files.write(new File(dir, "mmkv.default").toPath(), file);
    Files.write(new File(dir, "mmkv.default.crc").toPath(), meta(size, 0));
    JSONObject entries = MmkvFiles.read(dir, "mmkv.default").getJSONObject("entries");
    assertEquals(true, entries.getJSONObject("IS_ONBOARDED").getBoolean("value"));
    assertEquals("dark", entries.getJSONObject("THEME_MODE").getString("value"));
  }

  /** [value] followed by MMKV's expiry time, [expires] seconds since the epoch. */
  private static byte[] expiring(byte[] value, long expires) {
    return ByteBuffer.allocate(value.length + 4)
        .order(ByteOrder.LITTLE_ENDIAN)
        .put(value)
        .putInt((int) expires)
        .array();
  }

  private static Map<String, byte[]> decodeExpiring(byte[] file, long now) {
    int size = ByteBuffer.wrap(file).order(ByteOrder.LITTLE_ENDIAN).getInt(0);
    return MmkvFiles.decode(file, meta(size, 1), now);
  }

  @Test
  public void expiringValuesLoseTheirExpiryTime() {
    byte[] file =
        store(
            "THEME_MODE", expiring(string("dark"), 2_000),
            "LANG", expiring(string("en"), 0));
    Map<String, byte[]> items = decodeExpiring(file, 1_000);
    assertArrayEquals(string("dark"), items.get("THEME_MODE"));
    assertArrayEquals(string("en"), items.get("LANG"));
  }

  @Test
  public void anExpiredValueIsAbsentAndDoesNotRevealAnEarlierOne() {
    byte[] file =
        store(
            "THEME_MODE", expiring(string("light"), 0),
            "THEME_MODE", expiring(string("dark"), 1_000),
            "TOKEN", expiring(string("abc"), 1_000));
    Map<String, byte[]> items = decodeExpiring(file, 1_000);
    assertTrue(items.isEmpty());
  }

  @Test
  public void anExpiryPast2038IsStillInTheFuture() {
    byte[] file = store("THEME_MODE", expiring(string("dark"), 0xFFFF_FFF0L));
    assertArrayEquals(string("dark"), decodeExpiring(file, 1_000).get("THEME_MODE"));
  }
}
