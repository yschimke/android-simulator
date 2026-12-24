package ee.schimke.composeai.simulator;

import org.json.JSONException;
import org.json.JSONObject;

/** A {@link JSONObject} built without its checked exceptions. */
final class FindingJson {
  private final JSONObject object = new JSONObject();

  FindingJson put(String key, Object value) {
    try {
      object.put(key, value == null ? JSONObject.NULL : value);
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return this;
  }

  JSONObject object() {
    return object;
  }
}
