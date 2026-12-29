package ee.schimke.composeai.simulator.genai;

import android.graphics.Bitmap;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import org.json.JSONException;
import org.json.JSONObject;

/** What the ways to {@link OnDeviceModel} share: parts of its OpenAI-style chat requests. */
final class ChatRequests {
  static final long MODEL_BYTES = 3_000_000_000L;

  /** {@code FunctionType}'s values, as JSON Schema names them. */
  static final String[] SCHEMA_TYPES = {
    null, "string", "number", "integer", "boolean", "array", "object", "null"
  };

  private ChatRequests() {}

  static String callId(Object id, String name) {
    return id == null || id.toString().isEmpty() ? "call_" + name : id.toString();
  }

  static JSONObject image(Bitmap bitmap) throws JSONException {
    ByteArrayOutputStream png = new ByteArrayOutputStream();
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
    String url = "data:image/png;base64," + Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP);
    return new JSONObject()
        .put("type", "image_url")
        .put("image_url", new JSONObject().put("url", url));
  }
}
