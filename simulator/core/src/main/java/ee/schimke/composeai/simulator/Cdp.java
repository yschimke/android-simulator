package ee.schimke.composeai.simulator;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A Chrome DevTools Protocol connection: JSON-RPC over the browser's WebSocket, with flattened
 * target sessions ({@code Target.attachToTarget} {@code flatten: true}), so one socket carries the
 * browser's commands and every page's.
 *
 * <p>No dependency beyond the JDK's {@code java.net.http} and {@code org.json}. Events arrive on
 * the socket's thread, in order, each to the listener of its session.
 */
final class Cdp implements AutoCloseable {

  /** How long a command may take before {@link #call} gives up on it. */
  static final long TIMEOUT_MS = 15_000;

  /** Hears the events of one session: the browser's ({@code ""}) or one page's. */
  interface Listener {
    void event(String method, JSONObject params);
  }

  private final WebSocket socket;
  private final AtomicInteger ids = new AtomicInteger();
  private final Map<Integer, CompletableFuture<JSONObject>> pending = new ConcurrentHashMap<>();
  private final Map<String, List<Listener>> listeners = new ConcurrentHashMap<>();
  private final CompletableFuture<Void> closed = new CompletableFuture<>();

  private Cdp(WebSocket socket) {
    this.socket = socket;
  }

  /**
   * Connects to the browser's DevTools endpoint [url] ({@code ws://127.0.0.1:<port>/devtools/…}).
   */
  static Cdp connect(String url) throws Exception {
    Receiver receiver = new Receiver();
    WebSocket socket =
        HttpClient.newBuilder()
            // A host proxy (an agent's, a corporate one) must not see the loopback socket.
            .proxy(HttpClient.Builder.NO_PROXY)
            .build()
            .newWebSocketBuilder()
            .buildAsync(URI.create(url), receiver)
            .get(TIMEOUT_MS, TimeUnit.MILLISECONDS);
    Cdp cdp = new Cdp(socket);
    receiver.cdp = cdp;
    return cdp;
  }

  /** Routes [sessionId]'s events ({@code ""} for the browser's own) to [listener] too. */
  void listen(String sessionId, Listener listener) {
    listeners.computeIfAbsent(sessionId, id -> new CopyOnWriteArrayList<>()).add(listener);
  }

  /** [listener] hears no more of [sessionId]'s events. */
  void unlisten(String sessionId, Listener listener) {
    List<Listener> list = listeners.get(sessionId);
    if (list != null) list.remove(listener);
  }

  /** Sends [method] without waiting for its answer. */
  CompletableFuture<JSONObject> send(String sessionId, String method, JSONObject params) {
    int id = ids.incrementAndGet();
    CompletableFuture<JSONObject> answer = new CompletableFuture<>();
    if (closed.isDone()) {
      answer.completeExceptionally(new IllegalStateException("the browser has gone"));
      return answer;
    }
    pending.put(id, answer);
    try {
      JSONObject message = new JSONObject().put("id", id).put("method", method);
      message.put("params", params == null ? new JSONObject() : params);
      if (sessionId != null && !sessionId.isEmpty()) message.put("sessionId", sessionId);
      synchronized (socket) {
        // One frame at a time: WebSocket.sendText may not overlap an unfinished send.
        socket.sendText(message.toString(), true).join();
      }
    } catch (JSONException | RuntimeException e) {
      pending.remove(id);
      answer.completeExceptionally(e);
    }
    return answer;
  }

  /** Sends [method] and waits for its result; a protocol error is thrown. */
  JSONObject call(String sessionId, String method, JSONObject params) {
    return call(sessionId, method, params, TIMEOUT_MS);
  }

  /** As {@link #call(String, String, JSONObject)}, waiting at most [timeoutMs]. */
  JSONObject call(String sessionId, String method, JSONObject params, long timeoutMs) {
    try {
      return send(sessionId, method, params).get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (java.util.concurrent.ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException(method + ": " + cause, cause);
    } catch (java.util.concurrent.TimeoutException e) {
      throw new IllegalStateException(method + ": no answer in " + timeoutMs + " ms");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(method + ": interrupted");
    }
  }

  boolean isOpen() {
    return !closed.isDone();
  }

  @Override
  public void close() {
    try {
      socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(2, TimeUnit.SECONDS);
    } catch (Exception e) {
      socket.abort();
    }
    gone(new IllegalStateException("closed"));
  }

  private void gone(Throwable why) {
    closed.complete(null);
    for (CompletableFuture<JSONObject> answer : pending.values()) answer.completeExceptionally(why);
    pending.clear();
  }

  private void receive(String text) {
    JSONObject message;
    try {
      message = new JSONObject(text);
    } catch (JSONException e) {
      return;
    }
    if (message.has("id")) {
      CompletableFuture<JSONObject> answer = pending.remove(message.optInt("id"));
      if (answer == null) return;
      JSONObject error = message.optJSONObject("error");
      if (error != null) {
        answer.completeExceptionally(
            new CdpException(error.optString("message", error.toString())));
      } else {
        JSONObject result = message.optJSONObject("result");
        answer.complete(result == null ? new JSONObject() : result);
      }
      return;
    }
    String method = message.optString("method", "");
    if (method.isEmpty()) return;
    List<Listener> list = listeners.get(message.optString("sessionId", ""));
    if (list == null) return;
    JSONObject params = message.optJSONObject("params");
    for (Listener listener : list) {
      try {
        listener.event(method, params == null ? new JSONObject() : params);
      } catch (RuntimeException e) {
        System.err.println("browser: " + method + " listener failed: " + e);
      }
    }
  }

  /** A command the browser refused. */
  static final class CdpException extends RuntimeException {
    CdpException(String message) {
      super(message);
    }
  }

  private static final class Receiver implements WebSocket.Listener {
    volatile Cdp cdp;
    private final StringBuilder partial = new StringBuilder();

    @Override
    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
      partial.append(data);
      if (last) {
        String text = partial.toString();
        partial.setLength(0);
        Cdp target = cdp;
        if (target != null) target.receive(text);
      }
      socket.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
      Cdp target = cdp;
      if (target != null) target.gone(new IllegalStateException("the browser closed: " + reason));
      return null;
    }

    @Override
    public void onError(WebSocket socket, Throwable error) {
      Cdp target = cdp;
      if (target != null) target.gone(error);
    }
  }
}
