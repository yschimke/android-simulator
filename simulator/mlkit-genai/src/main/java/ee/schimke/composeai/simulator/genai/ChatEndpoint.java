package ee.schimke.composeai.simulator.genai;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.TreeMap;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A model behind an OpenAI-compatible {@code /chat/completions} (Ollama, LM Studio, llama.cpp,
 * vLLM, a proxy in front of another), streamed.
 *
 * <p>Its traffic is the host's, not the device's: {@code java.net.http} passes the simulated
 * network's sockets by, so the "on-device" model still answers in airplane mode.
 */
final class ChatEndpoint {
  private final String url;
  private final String model;
  private final Duration timeout;

  ChatEndpoint(String base, String model, long timeoutMs) {
    String trimmed = base.endsWith("/") ? base.substring(0, base.length() - 1) : base;
    this.url = trimmed + "/chat/completions";
    this.model = model;
    this.timeout = Duration.ofMillis(timeoutMs);
  }

  /** Asks for {@code request}, passing each piece of text on as it comes. Blocks. */
  ModelReply ask(JSONObject request, Consumer<String> onText)
      throws ModelFailure, IOException, InterruptedException, JSONException {
    JSONObject body = new JSONObject(request.toString()).put("model", model).put("stream", true);
    HttpResponse<InputStream> response =
        HttpClient.newBuilder()
            .version(HttpClient.Version.HTTP_1_1)
            .connectTimeout(Duration.ofSeconds(10))
            .build()
            .send(
                HttpRequest.newBuilder(URI.create(url))
                    .timeout(timeout)
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(body.toString()))
                    .build(),
                HttpResponse.BodyHandlers.ofInputStream());
    try (InputStream in = response.body()) {
      if (response.statusCode() != 200) {
        String error = new String(in.readNBytes(2000), StandardCharsets.UTF_8);
        throw new ModelFailure(
            ModelFailure.REQUEST_PROCESSING_ERROR,
            url + " answered " + response.statusCode() + ": " + error);
      }
      return read(new BufferedReader(new InputStreamReader(in, StandardCharsets.UTF_8)), onText);
    }
  }

  /** Reads the server-sent events of a streamed completion. */
  static ModelReply read(BufferedReader events, Consumer<String> onText)
      throws IOException, JSONException, ModelFailure {
    StringBuilder text = new StringBuilder();
    TreeMap<Integer, String[]> calls = new TreeMap<>(); // index -> id, name, arguments so far
    boolean truncated = false;
    String line;
    while ((line = events.readLine()) != null) {
      if (!line.startsWith("data:")) continue;
      String data = line.substring(5).trim();
      if (data.equals("[DONE]")) break;
      JSONObject event = new JSONObject(data);
      if (event.has("error")) {
        throw new ModelFailure(ModelFailure.RESPONSE_GENERATION_ERROR, event.get("error").toString());
      }
      JSONArray choices = event.optJSONArray("choices");
      JSONObject choice = choices != null ? choices.optJSONObject(0) : null;
      if (choice == null) continue;
      if ("length".equals(choice.opt("finish_reason"))) truncated = true;
      JSONObject delta = choice.optJSONObject("delta");
      if (delta == null) continue;
      String piece = delta.isNull("content") ? "" : delta.optString("content", "");
      if (!piece.isEmpty()) {
        text.append(piece);
        onText.accept(piece);
      }
      JSONArray toolCalls = delta.optJSONArray("tool_calls");
      for (int i = 0; toolCalls != null && i < toolCalls.length(); i++) {
        JSONObject part = toolCalls.getJSONObject(i);
        String[] call =
            calls.computeIfAbsent(part.optInt("index", i), k -> new String[] {"", "", ""});
        if (!part.isNull("id")) call[0] = part.optString("id", call[0]);
        JSONObject function = part.optJSONObject("function");
        if (function == null) continue;
        if (!function.isNull("name")) call[1] += function.optString("name", "");
        if (!function.isNull("arguments")) call[2] += function.optString("arguments", "");
      }
    }
    JSONArray functionCalls = new JSONArray();
    for (String[] call : calls.values()) {
      functionCalls.put(ModelReply.functionCall(call[0], call[1], call[2]));
    }
    return new ModelReply(text.toString(), functionCalls, truncated);
  }
}
