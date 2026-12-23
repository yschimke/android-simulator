package ee.schimke.composeai.simulator.genai;

import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** One answer of the model: text, function calls, or an error, whoever gave it. */
final class ModelReply {
  final String text;

  /** {@code [{"id", "name", "arguments": {…}}]}, never null. */
  final JSONArray functionCalls;

  /** Whether the answer was cut at the request's output token limit. */
  final boolean truncated;

  ModelReply(String text, JSONArray functionCalls, boolean truncated) {
    this.text = text != null ? text : "";
    this.functionCalls = functionCalls != null ? functionCalls : new JSONArray();
    this.truncated = truncated;
  }

  /**
   * Reads {@code {text?, functionCalls?, finishReason?}} as the {@code genai} command and its
   * {@code replies} give it.
   */
  static ModelReply parse(JSONObject json) throws JSONException {
    JSONArray calls = new JSONArray();
    JSONArray given = json.optJSONArray("functionCalls");
    for (int i = 0; given != null && i < given.length(); i++) {
      JSONObject call = given.getJSONObject(i);
      calls.put(functionCall(call.optString("id", ""), call.getString("name"), call.opt("arguments")));
    }
    String text = json.optString("text", "");
    if (text.isEmpty() && calls.length() == 0) {
      throw new IllegalArgumentException("a reply needs text, functionCalls or error");
    }
    return new ModelReply(text, calls, "length".equals(json.optString("finishReason")));
  }

  /** {@code arguments} is an object, or its JSON text as OpenAI-compatible servers send it. */
  static JSONObject functionCall(String id, String name, Object arguments) throws JSONException {
    JSONObject args;
    if (arguments instanceof JSONObject) {
      args = (JSONObject) arguments;
    } else if (arguments == null || JSONObject.NULL.equals(arguments) || "".equals(arguments)) {
      args = new JSONObject();
    } else {
      args = new JSONObject(arguments.toString());
    }
    return new JSONObject().put("id", id).put("name", name).put("arguments", args);
  }
}
