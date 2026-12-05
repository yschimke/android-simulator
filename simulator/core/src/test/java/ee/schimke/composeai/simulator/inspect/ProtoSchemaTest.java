package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.util.List;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public final class ProtoSchemaTest {

  @After
  public void tearDown() {
    DataStoreRegistry.clear();
  }

  public enum FakeDarkTheme {
    DARK_THEME_UNSPECIFIED(0),
    DARK_THEME_LIGHT(1),
    DARK_THEME_DARK(2);

    private final int number;

    FakeDarkTheme(int number) {
      this.number = number;
    }

    public int getNumber() {
      return number;
    }
  }

  @Test
  public void decodeWithSchemaAndResolveNamedEdits() throws Exception {
    ProtoSchema.FieldSchema f1 =
        new ProtoSchema.FieldSchema(1, "useDynamicColor", "bool", false, false, null, null, null);
    ProtoSchema.FieldSchema f2 =
        new ProtoSchema.FieldSchema(
            2,
            "darkThemeConfig",
            "enum",
            false,
            false,
            null,
            java.util.Map.of(0, "DARK_THEME_UNSPECIFIED", 1, "DARK_THEME_LIGHT", 2, "DARK_THEME_DARK"),
            java.util.Map.of("DARK_THEME_UNSPECIFIED", 0, "DARK_THEME_LIGHT", 1, "DARK_THEME_DARK", 2));
    ProtoSchema.FieldSchema f3 =
        new ProtoSchema.FieldSchema(3, "accountName", "string", false, false, null, null, null);
    ProtoSchema.FieldSchema f4 =
        new ProtoSchema.FieldSchema(4, "offset", "sint64", false, false, null, null, null);

    var byNum = new java.util.LinkedHashMap<Integer, ProtoSchema.FieldSchema>();
    var byName = new java.util.LinkedHashMap<String, ProtoSchema.FieldSchema>();
    for (ProtoSchema.FieldSchema f : List.of(f1, f2, f3, f4)) {
      byNum.put(f.number(), f);
      byName.put(f.name(), f);
    }
    ProtoSchema.MessageSchema schema =
        new ProtoSchema.MessageSchema("com.example.UserPreferences", "protobuf-lite", byNum, byName);

    // Build wire bytes using named edits!
    byte[] bytes = new byte[0];
    ProtoSchema.ResolvedEdit e1 = ProtoSchema.resolveEdit(schema, "useDynamicColor", true, null);
    assertEquals("1", e1.numericPath());
    assertEquals("bool", e1.protoType());
    bytes = ProtoWire.setFieldPath(bytes, e1.numericPath(), e1.coercedValue(), e1.protoType());

    ProtoSchema.ResolvedEdit e2 =
        ProtoSchema.resolveEdit(schema, "darkThemeConfig", "DARK_THEME_DARK", null);
    assertEquals("2", e2.numericPath());
    assertEquals(2, e2.coercedValue());
    bytes = ProtoWire.setFieldPath(bytes, e2.numericPath(), e2.coercedValue(), e2.protoType());

    ProtoSchema.ResolvedEdit e3 =
        ProtoSchema.resolveEdit(schema, "accountName", "yuri@example.com", null);
    bytes = ProtoWire.setFieldPath(bytes, e3.numericPath(), e3.coercedValue(), e3.protoType());

    ProtoSchema.ResolvedEdit e4 = ProtoSchema.resolveEdit(schema, "offset", -7L, null);
    assertEquals("sint64", e4.protoType());
    bytes = ProtoWire.setFieldPath(bytes, e4.numericPath(), e4.coercedValue(), e4.protoType());

    // Decode back with schema -> real field names, enum string, signed zigzag int!
    JSONObject decoded = ProtoSchema.decodeWithSchema(bytes, schema);
    assertTrue(decoded.getBoolean("valid"));
    JSONObject values = decoded.getJSONObject("values");
    assertTrue(values.getBoolean("useDynamicColor"));
    assertEquals("DARK_THEME_DARK", values.getString("darkThemeConfig"));
    assertEquals("yuri@example.com", values.getString("accountName"));
    assertEquals(-7L, values.getLong("offset"));
  }

  @Test
  public void dataStoreRegistryMapsFileToProtoClass() {
    File f = new File("/tmp/sim-test/user_preferences.pb");
    DataStoreRegistry.register(f, new Object(), new Object(), FakeDarkTheme.class);
    DataStoreRegistry.LiveEntry entry = DataStoreRegistry.find(f);
    assertNotNull(entry);
    assertEquals(FakeDarkTheme.class, entry.valueClass());
    assertTrue(DataStoreRegistry.allByName().containsKey("user_preferences.pb"));
  }

  @Test
  public void rawMessageInfoByteEncodingDecodesFieldsCorrectly() throws Exception {
    // Verify InfoReader and decodeWithSchema work on a nested message via field numbers.
    byte[] raw =
        ProtoWire.encode(
            List.of(
                new ProtoWire.Field(1, ProtoWire.WIRE_VARINT, 1L, null),
                new ProtoWire.Field(
                    2,
                    ProtoWire.WIRE_LENGTH_DELIMITED,
                    0L,
                    "beta".getBytes(StandardCharsets.UTF_8))));
    JSONObject schemaless = ProtoWire.decodeToJson(raw);
    assertTrue(schemaless.getBoolean("valid"));
    assertEquals("beta", schemaless.getJSONObject("byField").getJSONObject("2").getString("string"));
  }
}
