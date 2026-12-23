package ee.schimke.composeai.simulator.genai;

import android.graphics.Bitmap;
import android.util.Base64;
import java.io.ByteArrayOutputStream;
import java.lang.reflect.Constructor;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A {@code GenerativeModel} over {@link OnDeviceModel}, made of the app's own ML Kit classes by
 * reflection. The app's requests are turned into OpenAI-style chat requests, which any agent or
 * model server reads, and the answers back into ML Kit's.
 *
 * <p>Not simulated: typed (structured) output, context caches, and the {@code ListenableFuture}
 * client for Java.
 */
public final class GenAiClient {
  private static final String PROMPT = "com.google.mlkit.genai.prompt.";
  private static final String COMMON = "com.google.mlkit.genai.common.";
  private static final long MODEL_BYTES = 3_000_000_000L;

  /** {@code FunctionType}'s values, as JSON Schema names them. */
  private static final String[] SCHEMA_TYPES = {
    null, "string", "number", "integer", "boolean", "array", "object", "null"
  };

  private final ClassLoader loader;
  private final OnDeviceModel engine;
  private final Coroutines coroutines;

  private GenAiClient(ClassLoader loader, OnDeviceModel engine) throws ReflectiveOperationException {
    this.loader = loader;
    this.engine = engine;
    this.coroutines = new Coroutines(loader, engine.executor);
  }

  /** A client whose ML Kit classes come from {@code loader}. */
  public static Object create(ClassLoader loader) {
    try {
      GenAiClient client = new GenAiClient(loader, OnDeviceModel.current());
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {Class.forName(PROMPT + "GenerativeModel", false, loader)},
          client::invoke);
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(
          "This app's ML Kit GenAI isn't one the simulator knows: " + e, e);
    }
  }

  private Object invoke(Object proxy, Method method, Object[] args) throws Throwable {
    switch (method.getName()) {
      case "checkStatus":
        return engine.featureStatus();
      case "getBaseModelName":
        return engine.modelName();
      case "getTokenLimit":
        return engine.tokenLimit();
      case "getAvailableFeatures":
        return Collections.emptyList();
      case "isSystemPromptAvailable":
        return true;
      case "isCachingFeatureAvailable":
      case "isStructuredOutputFeatureAvailable":
      case "isThinkingModeAvailable":
        return false;
      case "deleteSessionCache":
        return true;
      case "warmup":
      case "clearImplicitCaches":
      case "clearAllSessionCaches":
        return coroutines.unit;
      case "close":
        return null;
      case "download":
        return coroutines.flow(this::download);
      case "countTokens":
        if (!isRequest(args[0])) return unsupported("typed requests", args[args.length - 1]);
        return newInstance(
            PROMPT + "CountTokensResponse", OnDeviceModel.promptTokens(toJson(args[0])));
      case "generateContentStream":
        Object streamed = request(args[0]);
        return coroutines.flow(() -> generate(streamed, true, null));
      case "generateContent":
        Object caller = args[args.length - 1];
        if (!(args[0] instanceof String) && !isRequest(args[0])) {
          return unsupported("typed requests", caller);
        }
        return coroutines.suspend(
            whole(generate(request(args[0]), false, args.length == 3 ? args[1] : null)), caller);
      default:
        return Coroutines.objectMethod(proxy, method, args);
    }
  }

  private Object unsupported(String what, Object caller) {
    CompletableFuture<Object> failed = new CompletableFuture<>();
    failed.completeExceptionally(
        exception(
            new ModelFailure(
                ModelFailure.NOT_SUPPORTED, "The simulator's model doesn't answer " + what)));
    return coroutines.suspend(failed, caller);
  }

  private boolean isRequest(Object request) {
    return request.getClass().getName().equals(PROMPT + "GenerateContentRequest");
  }

  /** The request itself, or one for a plain prompt. */
  private Object request(Object given) throws Exception {
    if (!(given instanceof String)) return given;
    Object text = newInstance(PROMPT + "TextPart", given);
    Class<?> builder = load(PROMPT + "GenerateContentRequest$Builder");
    return call(builder.getConstructor(text.getClass()).newInstance(text), "build");
  }

  // --- answers ---

  private AsyncQueue download() {
    AsyncQueue out = new AsyncQueue();
    engine.executor.execute(
        () -> {
          try {
            String status = COMMON + "DownloadStatus$";
            out.put(newInstance(status + "DownloadStarted", MODEL_BYTES));
            out.put(newInstance(status + "DownloadProgress", MODEL_BYTES / 2));
            if (engine.finishDownload()) {
              out.put(load(status + "DownloadCompleted").getField("INSTANCE").get(null));
            } else {
              ModelFailure full =
                  new ModelFailure(ModelFailure.NOT_ENOUGH_DISK_SPACE, "Simulated failed download");
              out.put(newInstance(status + "DownloadFailed", exception(full)));
            }
            out.close(null);
          } catch (Exception e) {
            out.close(e);
          }
        });
    return out;
  }

  /**
   * Asks the model, giving {@code GenerateContentResponse}s: with {@code streaming} one for each
   * piece of text and a last one with the function calls and the finish reason, otherwise the whole
   * answer. {@code callback} is a {@code StreamingCallback} that hears the text too, or null.
   */
  private AsyncQueue generate(Object request, boolean streaming, Object callback) {
    AsyncQueue answers = new AsyncQueue();
    AsyncQueue pieces = new AsyncQueue();
    answers.onCancel(pieces::cancel);
    JSONObject json;
    try {
      json = toJson(request);
    } catch (Exception e) {
      answers.close(e);
      return answers;
    }
    engine.generate(json, pieces);
    int promptTokens = OnDeviceModel.promptTokens(json);
    forward(pieces, answers, streaming, callback, promptTokens);
    return answers;
  }

  private void forward(
      AsyncQueue from, AsyncQueue to, boolean streaming, Object callback, int promptTokens) {
    from.next()
        .whenComplete(
            (item, error) -> {
              try {
                if (error != null) {
                  Throwable cause = Coroutines.cause(error);
                  to.close(
                      cause instanceof ModelFailure ? exception((ModelFailure) cause) : cause);
                  return;
                }
                if (item == AsyncQueue.END) {
                  to.close(null);
                  return;
                }
                if (item instanceof ModelReply) {
                  ModelReply reply = (ModelReply) item;
                  to.put(response(reply, streaming ? "" : reply.text, promptTokens));
                } else {
                  if (callback != null) {
                    load(COMMON + "StreamingCallback")
                        .getMethod("onNewText", String.class)
                        .invoke(callback, item);
                  }
                  if (streaming) to.put(partial((String) item));
                }
                forward(from, to, streaming, callback, promptTokens);
              } catch (Exception e) {
                to.close(e);
              }
            });
  }

  private static CompletableFuture<Object> whole(AsyncQueue answers) {
    CompletableFuture<Object> result = answers.next();
    result.whenComplete((value, error) -> answers.cancel());
    return result;
  }

  private Object partial(String text) throws Exception {
    return response(text, Collections.emptyList(), null, null);
  }

  private Object response(ModelReply reply, String text, int promptTokens) throws Exception {
    List<Object> calls = new ArrayList<>();
    for (int i = 0; i < reply.functionCalls.length(); i++) {
      JSONObject call = reply.functionCalls.getJSONObject(i);
      String id = call.getString("id");
      Map<String, Object> arguments = argumentMap(call.getJSONObject("arguments"));
      calls.add(
          load(COMMON + "FunctionCall")
              .getConstructor(String.class, Map.class, String.class)
              .newInstance(call.getString("name"), arguments, id.isEmpty() ? null : id));
    }
    int candidate =
        OnDeviceModel.estimateTokens(reply.text)
            + (calls.isEmpty() ? 0 : OnDeviceModel.estimateTokens(reply.functionCalls.toString()));
    Object usage =
        load(PROMPT + "UsageMetadata")
            .getConstructor(int.class, int.class, int.class)
            .newInstance(promptTokens, candidate, promptTokens + candidate);
    return response(text, calls, reply.truncated ? 1 : 0, usage); // MAX_TOKENS or STOP
  }

  private Object response(String text, List<?> calls, Integer finishReason, Object usage)
      throws Exception {
    Class<?> marker = load("kotlin.jvm.internal.DefaultConstructorMarker");
    Object candidate =
        load(PROMPT + "Candidate")
            .getConstructor(String.class, List.class, Integer.class, marker)
            .newInstance(text, calls, finishReason, null);
    return load(PROMPT + "GenerateContentResponse")
        .getConstructor(List.class, List.class, load(PROMPT + "UsageMetadata"), marker)
        .newInstance(Collections.singletonList(candidate), Collections.emptyList(), usage, null);
  }

  private Map<String, Object> argumentMap(JSONObject json) throws Exception {
    Map<String, Object> map = new LinkedHashMap<>();
    for (Iterator<String> keys = json.keys(); keys.hasNext(); ) {
      String key = keys.next();
      if (!json.isNull(key)) map.put(key, argument(json.get(key)));
    }
    return map;
  }

  /** A {@code FunctionArgValue}. */
  private Object argument(Object value) throws Exception {
    String type = COMMON + "FunctionArgValue$";
    if (value instanceof Boolean) return newInstance(type + "BoolValue", value);
    if (value instanceof Integer) return newInstance(type + "IntValue", value);
    if (value instanceof Long) return newInstance(type + "LongValue", value);
    if (value instanceof Number) {
      return newInstance(type + "DoubleValue", ((Number) value).doubleValue());
    }
    if (value instanceof JSONObject) {
      return load(type + "MapValue")
          .getConstructor(Map.class)
          .newInstance(argumentMap((JSONObject) value));
    }
    if (value instanceof JSONArray) {
      List<Object> list = new ArrayList<>();
      JSONArray array = (JSONArray) value;
      for (int i = 0; i < array.length(); i++) {
        if (!array.isNull(i)) list.add(argument(array.get(i)));
      }
      return load(type + "ListValue").getConstructor(List.class).newInstance(list);
    }
    return newInstance(type + "StringValue", value.toString());
  }

  private Throwable exception(ModelFailure failure) {
    try {
      return (Throwable)
          load(COMMON + "GenAiException")
              .getConstructor(String.class, Throwable.class, int.class)
              .newInstance(failure.getMessage(), null, failure.code);
    } catch (ReflectiveOperationException e) {
      return failure;
    }
  }

  // --- requests ---

  /** The request as an OpenAI-style chat completion request, without a model name. */
  private JSONObject toJson(Object request) throws Exception {
    JSONArray messages = new JSONArray();
    StringBuilder system = new StringBuilder();
    for (String getter : new String[] {"getSystemInstruction", "getPromptPrefix"}) {
      Object part = call(request, getter);
      Object text = part != null ? call(part, "getTextString") : null;
      if (text == null || text.toString().isEmpty()) continue;
      if (system.length() > 0) system.append("\n\n");
      system.append(text);
    }
    if (system.length() > 0) {
      messages.put(new JSONObject().put("role", "system").put("content", system.toString()));
    }
    for (Object content : (List<?>) call(request, "getContents")) addMessages(messages, content);
    JSONObject json = new JSONObject().put("messages", messages);
    JSONArray tools = new JSONArray();
    Object declared = call(request, "getDynamicTools");
    if (declared != null) for (Object tool : (List<?>) declared) tools.put(tool(tool));
    if (tools.length() > 0) json.put("tools", tools);
    json.put("temperature", ((Number) call(request, "getTemperature")).doubleValue());
    int maxTokens = (Integer) call(request, "getMaxOutputTokens");
    if (maxTokens > 0) json.put("max_tokens", maxTokens);
    return json;
  }

  /** One ML Kit content is one message, or one for each function response in it. */
  private static void addMessages(JSONArray messages, Object content) throws Exception {
    boolean fromModel = ((Integer) call(content, "getRole")) == 1;
    StringBuilder text = new StringBuilder();
    JSONArray images = new JSONArray();
    JSONArray calls = new JSONArray();
    for (Object part : (List<?>) call(content, "getParts")) {
      switch (part.getClass().getSimpleName()) {
        case "TextPart":
          text.append(call(part, "getTextString"));
          break;
        case "ImagePart":
          images.put(image((Bitmap) call(part, "getBitmap")));
          break;
        case "FunctionCallPart":
          Object made = call(part, "getFunctionCall");
          String name = (String) call(made, "getName");
          calls.put(
              new JSONObject()
                  .put("id", callId(call(made, "getId"), name))
                  .put("type", "function")
                  .put(
                      "function",
                      new JSONObject()
                          .put("name", name)
                          .put("arguments", plain(call(made, "getArguments")).toString())));
          break;
        case "FunctionResponsePart":
          String function = (String) call(part, "getName");
          messages.put(
              new JSONObject()
                  .put("role", "tool")
                  .put("tool_call_id", callId(call(part, "getId"), function))
                  .put("name", function)
                  .put("content", plain(call(part, "getResponse")).toString()));
          break;
        default:
          throw new IllegalArgumentException("Not simulated: " + part.getClass().getName());
      }
    }
    if (text.length() == 0 && images.length() == 0 && calls.length() == 0) return;
    JSONObject message = new JSONObject().put("role", fromModel ? "assistant" : "user");
    if (images.length() > 0) {
      images.put(new JSONObject().put("type", "text").put("text", text.toString()));
      message.put("content", images);
    } else {
      message.put("content", text.toString());
    }
    if (calls.length() > 0) message.put("tool_calls", calls);
    messages.put(message);
  }

  private static String callId(Object id, String name) {
    return id == null || id.toString().isEmpty() ? "call_" + name : id.toString();
  }

  private static JSONObject image(Bitmap bitmap) throws JSONException {
    ByteArrayOutputStream png = new ByteArrayOutputStream();
    bitmap.compress(Bitmap.CompressFormat.PNG, 100, png);
    String url = "data:image/png;base64," + Base64.encodeToString(png.toByteArray(), Base64.NO_WRAP);
    return new JSONObject()
        .put("type", "image_url")
        .put("image_url", new JSONObject().put("url", url));
  }

  private static JSONObject tool(Object declaration) throws Exception {
    Object parameters = call(declaration, "getParameters");
    JSONObject schema =
        parameters != null
            ? schema(parameters)
            : new JSONObject().put("type", "object").put("properties", new JSONObject());
    return new JSONObject()
        .put("type", "function")
        .put(
            "function",
            new JSONObject()
                .put("name", call(declaration, "getName"))
                .put("description", call(declaration, "getDescription"))
                .put("parameters", schema));
  }

  /** A {@code FunctionSchema} as JSON Schema. */
  private static JSONObject schema(Object schema) throws Exception {
    JSONObject json = new JSONObject();
    json.put("type", SCHEMA_TYPES[(Integer) call(schema, "getType")]); // put drops a null
    for (String key : new String[] {"description", "format", "pattern", "required", "enum"}) {
      Object value =
          call(schema, "get" + Character.toUpperCase(key.charAt(0)) + key.substring(1));
      if (value instanceof Collection) {
        if (!((Collection<?>) value).isEmpty()) json.put(key, new JSONArray((Collection<?>) value));
      } else {
        json.put(key, value);
      }
    }
    Object items = call(schema, "getItems");
    if (items != null) json.put("items", schema(items));
    Object properties = call(schema, "getProperties");
    if (properties != null) {
      JSONObject children = new JSONObject();
      for (Map.Entry<?, ?> child : ((Map<?, ?>) properties).entrySet()) {
        children.put(child.getKey().toString(), schema(child.getValue()));
      }
      json.put("properties", children);
    }
    return json;
  }

  /** Function arguments and responses as plain JSON. */
  private static Object plain(Object value) throws Exception {
    if (value == null) return JSONObject.NULL;
    if (value instanceof Map) {
      JSONObject json = new JSONObject();
      for (Map.Entry<?, ?> entry : ((Map<?, ?>) value).entrySet()) {
        json.put(entry.getKey().toString(), plain(entry.getValue()));
      }
      return json;
    }
    if (value instanceof Collection) {
      JSONArray json = new JSONArray();
      for (Object item : (Collection<?>) value) json.put(plain(item));
      return json;
    }
    if (value.getClass().getName().startsWith(COMMON + "FunctionArgValue$")) {
      switch (value.getClass().getSimpleName()) {
        case "MapValue":
          return plain(call(value, "getMap"));
        case "ListValue":
          return plain(call(value, "getValues"));
        default:
          return plain(call(value, "getValue"));
      }
    }
    return value instanceof Number || value instanceof Boolean ? value : value.toString();
  }

  // --- reflection ---

  private Class<?> load(String name) throws ClassNotFoundException {
    return Class.forName(name, false, loader);
  }

  private static Object call(Object target, String getter) throws ReflectiveOperationException {
    try {
      Method method = target.getClass().getMethod(getter);
      method.setAccessible(true);
      return method.invoke(target);
    } catch (InvocationTargetException e) {
      throw new IllegalStateException(e.getCause());
    }
  }

  /** Makes a class whose only public one-argument constructor that fits takes {@code argument}. */
  private Object newInstance(String name, Object argument) throws ReflectiveOperationException {
    for (Constructor<?> constructor : load(name).getConstructors()) {
      if (constructor.getParameterCount() != 1) continue;
      try {
        return constructor.newInstance(argument);
      } catch (IllegalArgumentException wrongType) {
        // Another constructor's.
      }
    }
    throw new NoSuchMethodException(name + "(" + argument.getClass().getName() + ")");
  }
}
