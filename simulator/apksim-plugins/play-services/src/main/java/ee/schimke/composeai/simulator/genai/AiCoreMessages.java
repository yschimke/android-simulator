package ee.schimke.composeai.simulator.genai;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.bytes;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeBoolField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeDoubleField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeListField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeLongField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.graphics.Bitmap;
import android.os.Bundle;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.Fields;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/** AICore's request as the chat request {@link OnDeviceModel} takes, and the model's reply as AICore's result. */
final class AiCoreMessages {
  static final String RESULT_CALLBACK = "com.google.android.apps.aicore.aidl.ILLMResultWithInfoCallback";

  /** What a message of LLMRequest holds (its field 4): one part each. */
  private static final int TEXT = 0;
  private static final int BITMAP = 1;
  private static final int CALL = 6;
  private static final int RESPONSE = 7;
  private static final int TOOLS = 8;

  private static final String[] ROLES = {"user", "assistant", "system"};

  /** The kinds of a FunctionArgsValue (its field 1), and the field each is in. */
  private static final int STRING_KIND = 0;
  private static final int BOOL_KIND = 1;
  private static final int INT_KIND = 2;
  private static final int DOUBLE_KIND = 3;
  private static final int LIST_KIND = 4;
  private static final int LONG_KIND = 5;
  private static final int MAP_KIND = 6;

  private AiCoreMessages() {}

  // --- LLMRequest ---

  static JSONObject request(Fields request) throws JSONException {
    List<Fields> parts = new ArrayList<>();
    Fields prefix = request.object(18);
    if (prefix != null) parts.addAll(prefix.objects(1));
    parts.addAll(request.objects(1));
    JSONArray messages = new JSONArray();
    JSONArray tools = new JSONArray();
    tools(request.object(23), tools);
    for (Fields part : parts) add(part, messages, tools);
    JSONObject json = new JSONObject().put("messages", messages);
    if (tools.length() > 0) json.put("tools", tools);
    json.put("temperature", Double.parseDouble(Float.toString(request.floating(2, 0))));
    int maxTokens = request.integer(6, 0);
    if (maxTokens > 0) json.put("max_tokens", maxTokens);
    return json;
  }

  private static void add(Fields part, JSONArray messages, JSONArray tools) throws JSONException {
    int type = part.integer(4, TEXT);
    String role = ROLES[Math.min(part.integer(1, 0), ROLES.length - 1)];
    switch (type) {
      case TEXT:
        message(messages, role).put("content", joined(messages, part.string(2)));
        return;
      case BITMAP:
        image(message(messages, role), part.parcelable(3, Bitmap.CREATOR));
        return;
      case CALL:
        call(message(messages, "assistant"), part.object(10));
        return;
      case RESPONSE:
        Fields response = part.object(11);
        String name = response.string(2);
        messages.put(new JSONObject()
            .put("role", "tool")
            .put("tool_call_id", ChatRequests.callId(response.string(1), name))
            .put("name", name)
            .put("content", object(response.bundle(3, null)).toString()));
        return;
      case TOOLS:
        tools(part.object(12), tools);
        return;
      default:
        throw new IllegalArgumentException("Not simulated: a message of type " + type);
    }
  }

  /** The message that a part of {@code role} belongs to: the last one, or a new one after another's. */
  private static JSONObject message(JSONArray messages, String role) throws JSONException {
    JSONObject last = messages.optJSONObject(messages.length() - 1);
    if (last != null && role.equals(last.optString("role"))) return last;
    JSONObject message = new JSONObject().put("role", role).put("content", "");
    messages.put(message);
    return message;
  }

  /** The content of the last message with {@code text} after it: a string, or parts once it has a picture. */
  private static Object joined(JSONArray messages, String text) throws JSONException {
    Object content = messages.getJSONObject(messages.length() - 1).get("content");
    if (content instanceof JSONArray parts) return parts.put(textPart(text));
    return content.toString().isEmpty() ? text : content + "\n" + text;
  }

  private static JSONObject textPart(String text) throws JSONException {
    return new JSONObject().put("type", "text").put("text", text);
  }

  private static void image(JSONObject message, Bitmap bitmap) throws JSONException {
    Object content = message.get("content");
    JSONArray parts = content instanceof JSONArray given ? given : new JSONArray();
    if (content instanceof String text && !text.isEmpty()) parts.put(textPart(text));
    message.put("content", parts.put(ChatRequests.image(bitmap)));
  }

  private static void call(JSONObject message, Fields call) throws JSONException {
    if (!message.has("tool_calls")) message.put("tool_calls", new JSONArray());
    String name = call.string(1);
    message.getJSONArray("tool_calls").put(new JSONObject()
        .put("id", ChatRequests.callId(call.string(3), name))
        .put("type", "function")
        .put("function", new JSONObject().put("name", name).put("arguments", object(call.bundle(2, null)).toString())));
  }

  /** FunctionTools, as an OpenAI-style list. */
  private static void tools(Fields given, JSONArray tools) throws JSONException {
    if (given == null) return;
    for (Fields tool : given.objects(1)) {
      Fields parameters = tool.object(3);
      tools.put(new JSONObject()
          .put("type", "function")
          .put("function", new JSONObject()
              .put("name", tool.string(1))
              .put("description", tool.string(2))
              .put("parameters", parameters != null
                  ? schema(parameters)
                  : new JSONObject().put("type", "object").put("properties", new JSONObject()))));
    }
  }

  /** A ResponseSchema as JSON Schema: the fields that ML Kit's FunctionSchema has. */
  private static JSONObject schema(Fields schema) throws JSONException {
    JSONObject json = new JSONObject();
    json.put("type", ChatRequests.SCHEMA_TYPES[schema.integer(1, 0)]);  // (put drops a null)
    json.put("format", schema.string(2));
    json.put("description", schema.string(3));
    json.put("pattern", schema.string(16));
    list(json, "enum", schema.strings(5));
    list(json, "required", schema.strings(9));
    Fields items = schema.object(6);
    if (items != null) json.put("items", schema(items));
    Bundle properties = schema.bundle(20, null);
    if (properties != null) {
      JSONObject children = new JSONObject();
      for (String name : properties.keySet()) {
        children.put(name, schema(SafeParcels.read(properties.getBundle(name).getByteArray("schema_data"))));
      }
      json.put("properties", children);
    }
    return json;
  }

  private static void list(JSONObject json, String key, List<String> values) throws JSONException {
    if (values != null && !values.isEmpty()) json.put(key, new JSONArray(values));
  }

  /** The map that a Bundle of marshalled FunctionArgsValues is. */
  private static JSONObject object(Bundle values) throws JSONException {
    JSONObject json = new JSONObject();
    if (values == null) return json;
    for (String key : values.keySet()) json.put(key, value(SafeParcels.read(values.getByteArray(key))));
    return json;
  }

  private static Object value(Fields value) throws JSONException {
    switch (value.integer(1, STRING_KIND)) {
      case BOOL_KIND:
        return value.integer(3, 0) != 0;
      case INT_KIND:
        return value.integer(4, 0);
      case DOUBLE_KIND:
        return value.doubled(5, 0);
      case LIST_KIND:
        JSONArray list = new JSONArray();
        for (Fields item : value.objects(6)) list.put(value(item));
        return list;
      case LONG_KIND:
        return value.longer(7, 0);
      case MAP_KIND:
        return object(value.bundle(8, null));
      default:
        return value.string(2);
    }
  }

  // --- LLMResult ---

  /** The fields of the LLMResult that {@code reply} is. */
  static void result(Parcel p, ModelReply reply, int promptTokens) {
    int tokens = OnDeviceModel.estimateTokens(reply.text)
        + (reply.functionCalls.length() == 0 ? 0 : OnDeviceModel.estimateTokens(reply.functionCalls.toString()));
    writeListField(p, 1, List.of(reply), AiCoreMessages::reply);
    writeParcelableField(p, 2, out -> {  // InferenceEventTraceResult
      int trace = beginSafeParcel(out);
      writeIntField(out, 6, promptTokens);
      writeIntField(out, 7, tokens);
      finishSafeParcel(out, trace);
    });
  }

  private static void reply(Parcel p, ModelReply reply) {
    List<JSONObject> calls = new ArrayList<>();
    for (int i = 0; i < reply.functionCalls.length(); i++) calls.add(reply.functionCalls.optJSONObject(i));
    int object = beginSafeParcel(p);
    writeStringField(p, 1, reply.text);
    writeIntField(p, 3, reply.truncated ? 1 : 0);
    writeParcelableField(p, 5, out -> new Bundle().writeToParcel(out, 0));
    writeListField(p, 7, calls, AiCoreMessages::functionCall);
    finishSafeParcel(p, object);
  }

  private static void functionCall(Parcel p, JSONObject call) {
    String id = call.optString("id");
    int object = beginSafeParcel(p);
    writeStringField(p, 1, call.optString("name"));
    writeParcelableField(p, 2, out -> bundle(call.optJSONObject("arguments")).writeToParcel(out, 0));
    writeStringField(p, 3, id.isEmpty() ? null : id);
    finishSafeParcel(p, object);
  }

  private static Bundle bundle(JSONObject map) {
    Bundle values = new Bundle();
    for (Iterator<String> keys = map.keys(); keys.hasNext(); ) {
      String key = keys.next();
      if (!map.isNull(key)) values.putByteArray(key, bytes(p -> write(p, map.opt(key))));
    }
    return values;
  }

  /** A FunctionArgsValue. The client wants its string and its list whatever its kind. */
  private static void write(Parcel p, Object value) {
    List<Object> items = new ArrayList<>();
    if (value instanceof JSONArray list) {
      for (int i = 0; i < list.length(); i++) if (!list.isNull(i)) items.add(list.opt(i));
    }
    int kind = kind(value);
    int object = beginSafeParcel(p);
    writeIntField(p, 1, kind);
    writeStringField(p, 2, kind == STRING_KIND ? value.toString() : "");
    writeBoolField(p, 3, value instanceof Boolean on && on);
    writeIntField(p, 4, kind == INT_KIND ? (Integer) value : 0);
    writeDoubleField(p, 5, kind == DOUBLE_KIND ? ((Number) value).doubleValue() : 0);
    writeListField(p, 6, items, AiCoreMessages::write);
    writeLongField(p, 7, kind == LONG_KIND ? (Long) value : 0);
    if (value instanceof JSONObject map) writeParcelableField(p, 8, out -> bundle(map).writeToParcel(out, 0));
    finishSafeParcel(p, object);
  }

  private static int kind(Object value) {
    if (value instanceof Boolean) return BOOL_KIND;
    if (value instanceof Integer) return INT_KIND;
    if (value instanceof Long) return LONG_KIND;
    if (value instanceof Number) return DOUBLE_KIND;
    if (value instanceof JSONArray) return LIST_KIND;
    return value instanceof JSONObject ? MAP_KIND : STRING_KIND;
  }
}
