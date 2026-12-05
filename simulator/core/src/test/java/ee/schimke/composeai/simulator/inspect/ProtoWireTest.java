package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public final class ProtoWireTest {

  @Test
  public void decodesPrimitivesStringsNestedMessagesAndRepeatedFields() throws Exception {
    byte[] nested =
        ProtoWire.encode(
            List.of(
                new ProtoWire.Field(1, ProtoWire.WIRE_VARINT, 1L, null),
                new ProtoWire.Field(
                    2,
                    ProtoWire.WIRE_LENGTH_DELIMITED,
                    0L,
                    "dark".getBytes(StandardCharsets.UTF_8))));

    byte[] binaryBlob = new byte[] {(byte) 0xFF, (byte) 0xFE, 0x00, 0x01};

    byte[] message =
        ProtoWire.encode(
            List.of(
                new ProtoWire.Field(1, ProtoWire.WIRE_VARINT, 1L, null),
                new ProtoWire.Field(2, ProtoWire.WIRE_VARINT, 42L, null),
                new ProtoWire.Field(
                    3, ProtoWire.WIRE_FIXED32, Float.floatToRawIntBits(1.5f) & 0xFFFFFFFFL, null),
                new ProtoWire.Field(
                    4, ProtoWire.WIRE_FIXED64, Double.doubleToRawLongBits(3.25), null),
                new ProtoWire.Field(
                    5,
                    ProtoWire.WIRE_LENGTH_DELIMITED,
                    0L,
                    "hello".getBytes(StandardCharsets.UTF_8)),
                new ProtoWire.Field(6, ProtoWire.WIRE_LENGTH_DELIMITED, 0L, nested),
                new ProtoWire.Field(7, ProtoWire.WIRE_LENGTH_DELIMITED, 0L, binaryBlob),
                new ProtoWire.Field(
                    8,
                    ProtoWire.WIRE_LENGTH_DELIMITED,
                    0L,
                    "tag_a".getBytes(StandardCharsets.UTF_8)),
                new ProtoWire.Field(
                    8,
                    ProtoWire.WIRE_LENGTH_DELIMITED,
                    0L,
                    "tag_b".getBytes(StandardCharsets.UTF_8))));

    JSONObject json = ProtoWire.decodeToJson(message);
    assertTrue(json.getBoolean("valid"));
    JSONObject byField = json.getJSONObject("byField");

    assertTrue(byField.getJSONObject("1").getBoolean("bool"));
    assertEquals(42L, byField.getJSONObject("2").getLong("value"));
    assertEquals(1.5f, (float) byField.getJSONObject("3").getDouble("float"), 0.0001f);
    assertEquals(3.25, byField.getJSONObject("4").getDouble("double"), 0.0001);
    assertEquals("hello", byField.getJSONObject("5").getString("string"));

    // Field 6 decoded recursively as a nested message
    JSONObject f6 = byField.getJSONObject("6").getJSONObject("message").getJSONObject("byField");
    assertTrue(f6.getJSONObject("1").getBoolean("bool"));
    assertEquals("dark", f6.getJSONObject("2").getString("string"));

    // Field 7 is binary -> base64
    assertEquals(
        Base64.getEncoder().encodeToString(binaryBlob), byField.getJSONObject("7").getString("base64"));

    // Field 8 is repeated -> JSONArray
    JSONArray repeated = byField.getJSONArray("8");
    assertEquals(2, repeated.length());
    assertEquals("tag_a", repeated.getJSONObject(0).getString("string"));
    assertEquals("tag_b", repeated.getJSONObject(1).getString("string"));
  }

  @Test
  public void setAndRemoveFieldPathsPreserveUntouchedFields() throws Exception {
    byte[] rawBlob = new byte[] {(byte) 0xDE, (byte) 0xAD, (byte) 0xBE, (byte) 0xEF};
    byte[] initial =
        ProtoWire.encode(
            List.of(
                new ProtoWire.Field(1, ProtoWire.WIRE_VARINT, 0L, null),
                new ProtoWire.Field(9, ProtoWire.WIRE_LENGTH_DELIMITED, 0L, rawBlob)));

    // Set top-level bool field 1 -> true, and create nested message 2.1 -> "beta" & 2.2 -> 99
    byte[] updated = ProtoWire.setFieldPath(initial, "1", true, "bool");
    updated = ProtoWire.setFieldPath(updated, "2.1", "beta", "string");
    updated = ProtoWire.setFieldPath(updated, "2.2", 99, "int");

    JSONObject decoded = ProtoWire.decodeToJson(updated);
    assertTrue(decoded.getBoolean("valid"));
    JSONObject byField = decoded.getJSONObject("byField");
    assertTrue(byField.getJSONObject("1").getBoolean("bool"));
    assertEquals(
        Base64.getEncoder().encodeToString(rawBlob), byField.getJSONObject("9").getString("base64"));

    JSONObject nested = byField.getJSONObject("2").getJSONObject("message").getJSONObject("byField");
    assertEquals("beta", nested.getJSONObject("1").getString("string"));
    assertEquals(99L, nested.getJSONObject("2").getLong("value"));

    // Remove nested field 2.2, keep 2.1 and field 9 untouched
    byte[] afterRemove = ProtoWire.removeFieldPath(updated, "2.2");
    JSONObject nestedAfter =
        ProtoWire.decodeToJson(afterRemove)
            .getJSONObject("byField")
            .getJSONObject("2")
            .getJSONObject("message")
            .getJSONObject("byField");
    assertEquals("beta", nestedAfter.getJSONObject("1").getString("string"));
    assertFalse(nestedAfter.has("2"));

    // Raw bytes of untouched field 9 are byte-for-byte identical.
    List<ProtoWire.Field> fields = ProtoWire.decode(afterRemove);
    ProtoWire.Field field9 = fields.stream().filter(f -> f.number() == 9).findFirst().orElseThrow();
    assertArrayEquals(rawBlob, field9.rawBytes());
  }

  @Test
  public void malformedBytesReturnValidFalseWithBase64() throws Exception {
    byte[] garbage = new byte[] {(byte) 0xFF, (byte) 0xFF, (byte) 0xFF};
    JSONObject json = ProtoWire.decodeToJson(garbage);
    assertFalse(json.getBoolean("valid"));
    assertEquals(Base64.getEncoder().encodeToString(garbage), json.getString("base64"));
  }
}
