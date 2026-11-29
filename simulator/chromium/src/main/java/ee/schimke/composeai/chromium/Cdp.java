package ee.schimke.composeai.chromium;

import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.WebSocket;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * A Chrome DevTools Protocol connection: JSON-RPC over the browser's WebSocket, with flattened
 * target sessions ({@code Target.attachToTarget} {@code flatten: true}), so one socket carries the
 * browser's commands and every page's. Nothing beyond the JDK's {@code java.net.http} and {@code
 * org.json}.
 *
 * <p>Two threads, so that no lock a caller holds can stall an answer:
 *
 * <ul>
 *   <li>the socket's own thread only reads: it completes each answer and queues each event, and
 *       takes no lock but this client's own short ones. A caller waiting in {@link #call} gets its
 *       answer whatever it holds and whatever a listener is doing. (A stage chained on {@link
 *       #send}'s future without {@code …Async} runs there too, so it must be as short.)
 *   <li>events go to their listeners on one thread of the connection's ({@code cdp-events}), in the
 *       order they came. A listener may {@link #call}, since its answer arrives on the socket's
 *       thread, but events wait behind it while it does, and Chromium may hold the answer until it
 *       hears back about one of those (a page's command waits while its document's {@code
 *       Fetch.requestPaused} is not continued): a listener should {@link #send} and not wait.
 * </ul>
 *
 * <p>Sends never wait either: each frame is queued behind the one before it, as the JDK's
 * WebSocket requires, without holding a lock while it goes out.
 */
public final class Cdp implements AutoCloseable {

  /** How long a command may take before {@link #call} gives up on it. */
  public static final long TIMEOUT_MS = 15_000;

  /** How long {@link #connect} waits for the socket to open. */
  public static final long CONNECT_TIMEOUT_MS = 10_000;

  /** Hears the events of one session: the browser's ({@code ""}) or one page's. */
  public interface Listener {
    void event(String method, JSONObject params);
  }

  /** Hears every session's events, with the session ({@code ""} for the browser's own). */
  public interface SessionListener {
    void event(String sessionId, String method, JSONObject params);
  }

  /** A command the browser answered with an error. */
  public static final class CdpException extends RuntimeException {
    public CdpException(String message) {
      super(message);
    }
  }

  private final WebSocket socket;
  private final AtomicInteger ids = new AtomicInteger();
  private final Map<Integer, CompletableFuture<JSONObject>> pending = new ConcurrentHashMap<>();
  private final Map<String, List<Listener>> listeners = new ConcurrentHashMap<>();
  private final List<SessionListener> everyListener = new CopyOnWriteArrayList<>();
  private final List<Runnable> onClose = new CopyOnWriteArrayList<>();
  private final CompletableFuture<Void> closed = new CompletableFuture<>();
  private final ExecutorService events =
      Executors.newSingleThreadExecutor(
          r -> {
            Thread thread = new Thread(r, "cdp-events");
            thread.setDaemon(true);
            return thread;
          });

  /** Guards only {@link #lastSend}: held to queue a frame, never while one goes out. */
  private final Object sendLock = new Object();

  private CompletableFuture<?> lastSend = CompletableFuture.completedFuture(null);

  private Cdp(WebSocket socket) {
    this.socket = socket;
  }

  /** Connects to a browser's DevTools endpoint ({@code ws://127.0.0.1:<port>/devtools/…}). */
  public static Cdp connect(String url) throws Exception {
    Receiver receiver = new Receiver();
    WebSocket socket =
        HttpClient.newBuilder()
            // A host proxy (an agent's, a corporate one) must not see the loopback socket.
            .proxy(HttpClient.Builder.NO_PROXY)
            .build()
            .newWebSocketBuilder()
            .buildAsync(URI.create(url), receiver)
            .get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
    Cdp cdp = new Cdp(socket);
    receiver.attach(cdp);
    return cdp;
  }

  /** Routes [sessionId]'s events ({@code ""} for the browser's own) to [listener] too. */
  public void listen(String sessionId, Listener listener) {
    listeners.computeIfAbsent(key(sessionId), id -> new CopyOnWriteArrayList<>()).add(listener);
  }

  /** [listener] hears no more of [sessionId]'s events. */
  public void unlisten(String sessionId, Listener listener) {
    List<Listener> list = listeners.get(key(sessionId));
    if (list != null) list.remove(listener);
  }

  /** Routes every session's events to [listener] too, after the session's own listeners. */
  public void listenAll(SessionListener listener) {
    everyListener.add(listener);
  }

  /** [listener] hears no more events. */
  public void unlistenAll(SessionListener listener) {
    everyListener.remove(listener);
  }

  /**
   * Runs [action] once the connection has gone (the browser closed it, or {@link #close}), on the
   * events thread after every event before it; at once if it has gone already.
   */
  public void onClose(Runnable action) {
    onClose.add(action);
    if (closed.isDone() && onClose.remove(action)) action.run();
  }

  /** Sends [method] without waiting for its answer, which the future completes with. */
  public CompletableFuture<JSONObject> send(String sessionId, String method, JSONObject params) {
    int id = ids.incrementAndGet();
    CompletableFuture<JSONObject> answer = new CompletableFuture<>();
    if (closed.isDone()) {
      answer.completeExceptionally(new IllegalStateException("the browser has gone"));
      return answer;
    }
    String text;
    try {
      JSONObject message = new JSONObject().put("id", id).put("method", method);
      message.put("params", params == null ? new JSONObject() : params);
      if (sessionId != null && !sessionId.isEmpty()) message.put("sessionId", sessionId);
      text = message.toString();
    } catch (Exception e) {
      // JSONException: unchecked in org.json:json (the CLI's), checked in Android's.
      answer.completeExceptionally(e);
      return answer;
    }
    pending.put(id, answer);
    synchronized (sendLock) {
      // One frame at a time: WebSocket.sendText may not overlap an unfinished send.
      lastSend =
          lastSend
              .handle((ignored, error) -> null)
              .thenCompose(ignored -> socket.sendText(text, true))
              .whenComplete(
                  (ignored, error) -> {
                    if (error == null) return;
                    CompletableFuture<JSONObject> failed = pending.remove(id);
                    if (failed != null) failed.completeExceptionally(error);
                  });
    }
    return answer;
  }

  /** Sends [method] and waits for its result; a protocol error is thrown ({@link CdpException}). */
  public JSONObject call(String sessionId, String method, JSONObject params) {
    return call(sessionId, method, params, TIMEOUT_MS);
  }

  /** As {@link #call(String, String, JSONObject)}, waiting at most [timeoutMs]. */
  public JSONObject call(String sessionId, String method, JSONObject params, long timeoutMs) {
    try {
      return send(sessionId, method, params).get(timeoutMs, TimeUnit.MILLISECONDS);
    } catch (ExecutionException e) {
      Throwable cause = e.getCause();
      if (cause instanceof RuntimeException runtime) throw runtime;
      throw new IllegalStateException(method + ": " + cause, cause);
    } catch (TimeoutException e) {
      throw new IllegalStateException(method + ": no answer in " + timeoutMs + " ms");
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new IllegalStateException(method + ": interrupted");
    }
  }

  public boolean isOpen() {
    return !closed.isDone();
  }

  @Override
  public void close() {
    if (!closed.isDone()) {
      try {
        socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(2, TimeUnit.SECONDS);
      } catch (Exception e) {
        // Aborted below.
      }
    }
    socket.abort();
    gone(new IllegalStateException("the browser connection closed"));
  }

  private void gone(Throwable why) {
    if (!closed.complete(null)) return;
    for (Integer id : pending.keySet()) {
      CompletableFuture<JSONObject> answer = pending.remove(id);
      if (answer != null) answer.completeExceptionally(why);
    }
    try {
      events.execute(
          () -> {
            for (Runnable action : onClose) {
              if (!onClose.remove(action)) continue;
              try {
                action.run();
              } catch (RuntimeException e) {
                System.err.println("browser: a close listener failed: " + e);
              }
            }
          });
    } catch (java.util.concurrent.RejectedExecutionException e) {
      // Shut down already.
    }
    events.shutdown();
  }

  /** On the socket's thread: answers complete here, events go to the events thread. */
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
    String sessionId = message.optString("sessionId", "");
    JSONObject given = message.optJSONObject("params");
    JSONObject params = given == null ? new JSONObject() : given;
    try {
      events.execute(() -> dispatch(sessionId, method, params));
    } catch (java.util.concurrent.RejectedExecutionException e) {
      // Closed: no one is listening.
    }
  }

  private void dispatch(String sessionId, String method, JSONObject params) {
    List<Listener> list = listeners.get(sessionId);
    if (list != null) {
      for (Listener listener : list) {
        try {
          listener.event(method, params);
        } catch (RuntimeException e) {
          System.err.println("browser: " + method + " listener failed: " + e);
        }
      }
    }
    for (SessionListener listener : everyListener) {
      try {
        listener.event(sessionId, method, params);
      } catch (RuntimeException e) {
        System.err.println("browser: " + method + " listener failed: " + e);
      }
    }
  }

  private static String key(String sessionId) {
    return sessionId == null ? "" : sessionId;
  }

  private static final class Receiver implements WebSocket.Listener {
    private final CompletableFuture<Cdp> cdp = new CompletableFuture<>();
    private final StringBuilder partial = new StringBuilder();

    void attach(Cdp target) {
      cdp.complete(target);
    }

    /** The connection, once {@link #connect} has made it: a frame can come before that returns. */
    private Cdp target() {
      try {
        return cdp.get(CONNECT_TIMEOUT_MS, TimeUnit.MILLISECONDS);
      } catch (Exception e) {
        return null;
      }
    }

    @Override
    public CompletionStage<?> onText(WebSocket socket, CharSequence data, boolean last) {
      partial.append(data);
      if (last) {
        String text = partial.toString();
        partial.setLength(0);
        Cdp target = target();
        if (target != null) target.receive(text);
      }
      socket.request(1);
      return null;
    }

    @Override
    public CompletionStage<?> onClose(WebSocket socket, int status, String reason) {
      Cdp target = target();
      if (target != null) target.gone(new IllegalStateException("the browser closed: " + reason));
      return null;
    }

    @Override
    public void onError(WebSocket socket, Throwable error) {
      Cdp target = target();
      if (target != null) target.gone(error);
    }
  }
}
