package ee.schimke.composeai.simulator.genai;

import ee.schimke.composeai.simulator.EngineBaseline;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.function.Consumer;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The device's Gemini Nano, as far as an app can tell through ML Kit: whether it is there, its
 * token limit, and what it answers. A prompt is answered by the first of these that is set up:
 *
 * <ol>
 *   <li>{@code replies}: answers given ahead, used in order (for a repeatable test);
 *   <li>{@code rules}: answers kept for whatever fits them ({@link ReplyRule}), used every time;
 *   <li>{@code endpoint}: a model behind an OpenAI-compatible API ({@link ChatEndpoint}), such as
 *       the open Gemma model of the same family;
 *   <li>whoever drives the simulator: a {@code genai} event carries the prompt, and {@code op:
 *       respond} answers it, whole or a piece ({@code delta}) at a time.
 * </ol>
 */
public final class OnDeviceModel {
  /** ML Kit documents "under 4000 tokens" for the Prompt API's input. */
  static final int DEFAULT_TOKEN_LIMIT = 4000;

  private static final long DEFAULT_TIMEOUT_MS = 300_000;

  private static volatile OnDeviceModel active;

  private static final class Pending {
    final JSONObject request;
    final AsyncQueue out;
    final CompletableFuture<ModelReply> reply = new CompletableFuture<>();
    final StringBuilder sofar = new StringBuilder();

    Pending(JSONObject request, AsyncQueue out) {
      this.request = request;
      this.out = out;
    }
  }

  final ExecutorService executor =
      Executors.newCachedThreadPool(
          task -> {
            Thread thread = new Thread(task, "sim-genai");
            thread.setDaemon(true);
            return thread;
          });

  private final EngineBaseline baseline = EngineBaseline.take("genai");
  private final Map<Integer, Pending> pending = new LinkedHashMap<>();
  private final Queue<JSONObject> replies = new ArrayDeque<>();
  private List<ReplyRule> rules = new ArrayList<>();
  private Consumer<JSONObject> listener;
  private String status;
  private String modelName;
  private String downloadOutcome;
  private int tokenLimit;
  private int tokensPerSecond;
  private String endpoint;
  private String model;
  private long timeoutMs;
  private int requests;
  private String lastPrompt = "";
  private boolean used;

  OnDeviceModel() {
    reset();
    baseline.apply(this::handle);
  }

  static OnDeviceModel install() {
    OnDeviceModel engine = new OnDeviceModel();
    active = engine;
    return engine;
  }

  static OnDeviceModel current() {
    OnDeviceModel engine = active;
    return engine != null ? engine : install();
  }

  void shutdown() {
    executor.shutdownNow();
  }

  synchronized void setListener(Consumer<JSONObject> listener) {
    this.listener = listener;
  }

  private void reset() {
    List<Pending> dropped;
    synchronized (this) {
      // An emulator has no AICore, and most devices no Gemini Nano: an app sees that until asked.
      status = "unavailable";
      modelName = "nano-v4";
      downloadOutcome = "ok";
      tokenLimit = DEFAULT_TOKEN_LIMIT;
      tokensPerSecond = 0;
      endpoint = "";
      model = "";
      timeoutMs = DEFAULT_TIMEOUT_MS;
      requests = 0;
      lastPrompt = "";
      replies.clear();
      rules = new ArrayList<>();
      dropped = new ArrayList<>(pending.values());
      pending.clear();
    }
    ModelFailure gone = new ModelFailure(ModelFailure.NOT_AVAILABLE, "The model was reset");
    for (Pending request : dropped) request.reply.completeExceptionally(gone);
  }

  // --- what the client asks ---

  /** {@code FeatureStatus}, by its place in {@link ModelStatus#NAMES}. */
  synchronized int featureStatus() {
    used = true;
    return Arrays.asList(ModelStatus.NAMES).indexOf(status);
  }

  synchronized boolean inUse() {
    return used;
  }

  synchronized String modelName() {
    return modelName;
  }

  synchronized int tokenLimit() {
    return tokenLimit;
  }

  /** Finishes the download: whether it worked, and the model is there from now on. */
  synchronized boolean finishDownload() {
    boolean ok = "ok".equals(downloadOutcome);
    status = ok ? "available" : "downloadable";
    return ok;
  }

  /** About four characters a token; ML Kit's own count needs the model's tokenizer. */
  static int estimateTokens(String text) {
    return (text.length() + 3) / 4;
  }

  /** The tokens of a request's messages and tools; a picture counts as 256. */
  static int promptTokens(JSONObject request) {
    int tokens = 0;
    JSONArray messages = request.optJSONArray("messages");
    for (int i = 0; messages != null && i < messages.length(); i++) {
      JSONObject message = messages.optJSONObject(i);
      JSONArray parts = message.optJSONArray("content");
      if (parts == null) {
        // Plain text counts as itself; the calls the model made count as they are written.
        tokens += estimateTokens(text(message));
        JSONArray calls = message.optJSONArray("tool_calls");
        if (calls != null) tokens += estimateTokens(calls.toString());
        continue;
      }
      for (int p = 0; p < parts.length(); p++) {
        JSONObject part = parts.optJSONObject(p);
        tokens += part.has("image_url") ? 256 : estimateTokens(part.optString("text"));
      }
    }
    JSONArray tools = request.optJSONArray("tools");
    return tools == null ? tokens : tokens + estimateTokens(tools.toString());
  }

  /**
   * Answers {@code request} (an OpenAI-style chat completion request) into {@code out}: each piece
   * of text as a {@code String}, then the whole {@link ModelReply}. Runs on {@link #executor}.
   */
  void generate(JSONObject request, AsyncQueue out) {
    executor.execute(
        () -> {
          try {
            ModelReply reply = answer(request, out);
            out.put(reply);
            out.close(null);
          } catch (ModelFailure e) {
            out.close(e);
          } catch (InterruptedException e) {
            out.close(new ModelFailure(ModelFailure.NOT_AVAILABLE, "The simulator is stopping"));
          } catch (Exception e) {
            out.close(new ModelFailure(ModelFailure.REQUEST_PROCESSING_ERROR, e.toString()));
          }
        });
  }

  private ModelReply answer(JSONObject request, AsyncQueue out) throws Exception {
    int tokens = promptTokens(request);
    JSONObject given;
    ChatEndpoint chat = null;
    List<ReplyRule> kept;
    int id;
    synchronized (this) {
      id = ++requests;
      lastPrompt = shorten(userText(request));
      if (!"available".equals(status)) {
        throw new ModelFailure(ModelFailure.NOT_AVAILABLE, "Gemini Nano is " + status);
      }
      if (tokens > tokenLimit) {
        throw new ModelFailure(
            ModelFailure.REQUEST_TOO_LARGE,
            "The prompt is about " + tokens + " tokens; the limit is " + tokenLimit);
      }
      given = replies.poll();
      kept = rules;
      if (!endpoint.isEmpty()) chat = new ChatEndpoint(endpoint, model, timeoutMs);
    }
    for (int i = 0; given == null && i < kept.size(); i++) given = kept.get(i).replyTo(request);
    if (given == null) {
      return chat != null ? chat.ask(request, out::put) : askDriver(id, request, tokens, out);
    }
    ModelReply reply = parseReply(given);
    stream(reply.text, out);
    return reply;
  }

  private static ModelReply parseReply(JSONObject json) throws JSONException, ModelFailure {
    if (json.has("error")) {
      throw ModelFailure.named(json.getString("error"), json.optString("message", ""));
    }
    return ModelReply.parse(json);
  }

  private ModelReply askDriver(int id, JSONObject request, int tokens, AsyncQueue out)
      throws Exception {
    Pending mine = new Pending(request, out);
    long timeout;
    synchronized (this) {
      timeout = timeoutMs;
      pending.put(id, mine);
    }
    out.onCancel(() -> mine.reply.cancel(false));
    if (out.isClosed()) mine.reply.cancel(false);
    emit(describe(id, request).put("op", "request").put("promptTokens", tokens));
    try {
      ModelReply reply = mine.reply.get(timeout, TimeUnit.MILLISECONDS);
      if (mine.sofar.length() == 0) stream(reply.text, out);
      return reply;
    } catch (TimeoutException e) {
      throw new ModelFailure(ModelFailure.BUSY, "Nobody answered genai prompt " + id);
    } catch (java.util.concurrent.CancellationException e) {
      emit(new JSONObject().put("op", "cancelled").put("promptId", id));
      throw new ModelFailure(ModelFailure.NOT_AVAILABLE, "The app stopped waiting");
    } catch (ExecutionException e) {
      throw e.getCause() instanceof ModelFailure ? (ModelFailure) e.getCause() : e;
    } finally {
      synchronized (this) {
        pending.remove(id);
      }
    }
  }

  /** Passes a whole answer on in pieces of about a token, at the set speed. */
  private void stream(String text, AsyncQueue out) throws InterruptedException {
    int speed;
    synchronized (this) {
      speed = tokensPerSecond;
    }
    if (text.isEmpty()) return;
    if (speed <= 0) {
      out.put(text);
      return;
    }
    for (int at = 0; at < text.length() && !out.isClosed(); at += 4) {
      out.put(text.substring(at, Math.min(text.length(), at + 4)));
      TimeUnit.MILLISECONDS.sleep(1000L / speed);
    }
  }

  private void emit(JSONObject body) {
    Consumer<JSONObject> to;
    synchronized (this) {
      to = listener;
    }
    if (to != null) to.accept(body);
  }

  /** The user's last message. */
  static String userText(JSONObject request) {
    JSONArray messages = request.optJSONArray("messages");
    for (int i = messages == null ? -1 : messages.length() - 1; i >= 0; i--) {
      JSONObject message = messages.optJSONObject(i);
      if (!"user".equals(message.optString("role"))) continue;
      String text = text(message);
      if (!text.isEmpty()) return text;
    }
    return "";
  }

  /** The text of a message, whether its content is a string or a list of parts. */
  static String text(JSONObject message) {
    JSONArray parts = message.optJSONArray("content");
    if (parts == null) return message.isNull("content") ? "" : message.optString("content");
    StringBuilder text = new StringBuilder();
    for (int i = 0; i < parts.length(); i++) text.append(parts.optJSONObject(i).optString("text"));
    return text.toString();
  }

  private static String shorten(String text) {
    return text.length() <= 200 ? text : text.substring(0, 199) + "…";
  }

  private static JSONObject describe(int id, JSONObject request) throws JSONException {
    return new JSONObject().put("promptId", id).put("request", request);
  }

  // --- the control protocol ("genai") ---

  JSONObject command(JSONObject c) throws JSONException {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) throws JSONException {
    if (EngineBaseline.isClear(c) || "clear".equals(c.optString("op"))) {
      reset();
      return stateJson();
    }
    String op = c.optString("op", "state");
    switch (op) {
      case "requests":
        return requestsJson();
      case "request":
        return requestJson(c.getInt("promptId"));
      case "respond":
        return respond(c);
      case "state":
        configure(c);
        return stateJson();
      default:
        throw new IllegalArgumentException("unknown genai op: " + op);
    }
  }

  private synchronized void configure(JSONObject c) throws JSONException {
    if (c.has("status")) {
      String wanted = c.getString("status");
      if (!Arrays.asList(ModelStatus.NAMES).contains(wanted)) {
        throw new IllegalArgumentException(
            "status is one of " + String.join(", ", ModelStatus.NAMES));
      }
      status = wanted;
    } else if (!c.optString("endpoint").isEmpty() || c.has("replies") || c.has("rules")) {
      status = "available"; // something to answer with, so a model that is there
    }
    if (c.has("downloadOutcome")) downloadOutcome = c.getString("downloadOutcome");
    if (c.has("modelName")) modelName = c.getString("modelName");
    if (c.has("tokenLimit")) tokenLimit = c.getInt("tokenLimit");
    if (c.has("tokensPerSecond")) tokensPerSecond = c.getInt("tokensPerSecond");
    if (c.has("endpoint")) endpoint = c.getString("endpoint");
    if (c.has("model")) model = c.getString("model");
    if (c.has("timeoutMs")) timeoutMs = c.getLong("timeoutMs");
    if (c.has("replies")) {
      JSONArray given = c.getJSONArray("replies");
      List<JSONObject> parsed = new ArrayList<>();
      for (int i = 0; i < given.length(); i++) {
        JSONObject reply = given.getJSONObject(i);
        checkReply(reply);
        parsed.add(reply);
      }
      replies.clear();
      replies.addAll(parsed);
    }
    if (c.has("rules")) {
      JSONArray given = c.getJSONArray("rules");
      List<ReplyRule> parsed = new ArrayList<>();
      for (int i = 0; i < given.length(); i++) {
        ReplyRule rule = ReplyRule.parse(given.getJSONObject(i));
        checkReply(given.getJSONObject(i).getJSONObject("reply"));
        parsed.add(rule);
      }
      rules = parsed;
    }
    if (!endpoint.isEmpty() && model.isEmpty()) {
      throw new IllegalArgumentException("an endpoint needs a model, for example gemma4:e4b");
    }
  }

  /** Says now, to whoever sets them, that a reply can't be used. */
  private static void checkReply(JSONObject reply) throws JSONException {
    try {
      parseReply(reply);
    } catch (ModelFailure asked) {
      // An error the reply asks for.
    }
  }

  private JSONObject respond(JSONObject c) throws JSONException {
    Pending waiting;
    int id;
    synchronized (this) {
      if (pending.isEmpty()) throw new IllegalStateException("no genai prompt is waiting");
      id = c.has("promptId") ? c.getInt("promptId") : pending.keySet().iterator().next();
      waiting = pending.get(id);
      if (waiting == null) {
        throw new IllegalArgumentException(
            "no genai prompt " + id + " is waiting; waiting: " + pending.keySet());
      }
    }
    if (c.has("delta")) {
      // A piece of an answer still being written; a respond without delta ends it.
      String piece = c.getString("delta");
      synchronized (waiting) {
        waiting.sofar.append(piece);
      }
      waiting.out.put(piece);
      return new JSONObject().put("answering", id);
    }
    try {
      String sofar;
      synchronized (waiting) {
        sofar = waiting.sofar.toString();
      }
      // The pieces are the answer's text, already passed on: the end needs only what they lack.
      if (!sofar.isEmpty() && !c.has("error")) c = new JSONObject(c.toString()).put("text", sofar);
      waiting.reply.complete(parseReply(c));
    } catch (ModelFailure e) {
      waiting.reply.completeExceptionally(e);
    }
    return new JSONObject().put("answered", id);
  }

  private synchronized JSONObject requestJson(int id) throws JSONException {
    Pending waiting = pending.get(id);
    if (waiting == null) throw new IllegalArgumentException("no genai prompt " + id);
    return describe(id, waiting.request);
  }

  private synchronized JSONObject requestsJson() throws JSONException {
    JSONArray list = new JSONArray();
    for (Map.Entry<Integer, Pending> entry : pending.entrySet()) {
      list.put(describe(entry.getKey(), entry.getValue().request));
    }
    return new JSONObject().put("requests", list);
  }

  synchronized JSONObject stateJson() throws JSONException {
    String by =
        !replies.isEmpty()
            ? "replies"
            : !rules.isEmpty() ? "rules" : !endpoint.isEmpty() ? "endpoint" : "agent";
    return new JSONObject()
        .put("status", status)
        .put("modelName", modelName)
        .put("tokenLimit", tokenLimit)
        .put("tokensPerSecond", tokensPerSecond)
        .put("downloadOutcome", downloadOutcome)
        .put("answeredBy", by)
        .put("endpoint", endpoint)
        .put("model", model)
        .put("replies", replies.size())
        .put("rules", rules.size())
        .put("pending", pending.size())
        .put("requests", requests)
        .put("lastPrompt", lastPrompt);
  }
}
