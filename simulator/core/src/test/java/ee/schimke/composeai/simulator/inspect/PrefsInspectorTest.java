package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.Map;
import java.util.Set;
import org.junit.Test;

public final class PrefsInspectorTest {

  @Test
  public void dataStorePreferencesProtoRoundTrip() {
    Map<String, PrefsInspector.DsValue> input = new LinkedHashMap<>();
    input.put("flag_beta", new PrefsInspector.DsValue("boolean", true));
    input.put("max_items", new PrefsInspector.DsValue("int", 42));
    input.put("last_sync", new PrefsInspector.DsValue("long", 1733356800000L));
    input.put("scale", new PrefsInspector.DsValue("float", 1.5f));
    input.put("ratio", new PrefsInspector.DsValue("double", 0.25));
    input.put("endpoint", new PrefsInspector.DsValue("string", "https://api.example.com"));
    input.put(
        "experiments",
        new PrefsInspector.DsValue("stringSet", new LinkedHashSet<>(Set.of("exp_a", "exp_b"))));

    byte[] encoded = PrefsInspector.encodePreferencesProto(input);
    Map<String, PrefsInspector.DsValue> decoded = PrefsInspector.decodePreferencesProto(encoded);

    assertEquals(input.size(), decoded.size());
    assertEquals(true, decoded.get("flag_beta").value());
    assertEquals(42, decoded.get("max_items").value());
    assertEquals(1733356800000L, decoded.get("last_sync").value());
    assertEquals(1.5f, (Float) decoded.get("scale").value(), 0.0001f);
    assertEquals(0.25, (Double) decoded.get("ratio").value(), 0.0001);
    assertEquals("https://api.example.com", decoded.get("endpoint").value());
    assertTrue(((Set<?>) decoded.get("experiments").value()).containsAll(Set.of("exp_a", "exp_b")));
  }
}
