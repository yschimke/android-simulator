package ee.schimke.composeai.cli.simulator.browser

import java.net.URI
import java.net.http.HttpClient
import java.net.http.WebSocket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A Chrome DevTools Protocol connection to a browser's DevTools websocket, with the JDK's own
 * websocket client: commands answer with their `result` (or fail with their `error`), and events go
 * to [onEvent] with the flat session they belong to (`Target.attachToTarget` `flatten`), null for
 * the browser's own.
 */
internal class Cdp
private constructor(
  private val onEvent: (method: String, params: JsonObject, sessionId: String?) -> Unit,
  private val onClose: () -> Unit,
) : WebSocket.Listener {

  private val ids = AtomicLong(1)
  private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
  private val partial = StringBuilder()
  private lateinit var socket: WebSocket
  @Volatile private var closed = false

  /** Sends [method] with [params], on [sessionId]'s target or the browser's. */
  fun send(
    method: String,
    params: JsonObject = JsonObject(emptyMap()),
    sessionId: String? = null,
  ): CompletableFuture<JsonObject> {
    val id = ids.getAndIncrement()
    val future = CompletableFuture<JsonObject>()
    if (closed) {
      future.completeExceptionally(IllegalStateException("the browser is gone"))
      return future
    }
    pending[id] = future
    val message = buildJsonObject {
      put("id", id)
      put("method", method)
      put("params", params)
      sessionId?.let { put("sessionId", it) }
    }
    synchronized(this) { socket.sendText(message.toString(), true).join() }
    return future
  }

  /** [send], waiting up to [timeoutMs] for the answer. */
  fun call(
    method: String,
    params: JsonObject = JsonObject(emptyMap()),
    sessionId: String? = null,
    timeoutMs: Long = DEFAULT_TIMEOUT_MS,
  ): JsonObject =
    try {
      send(method, params, sessionId).get(timeoutMs, TimeUnit.MILLISECONDS)
    } catch (e: java.util.concurrent.ExecutionException) {
      throw e.cause ?: e
    }

  fun close() {
    closed = true
    runCatching { socket.sendClose(WebSocket.NORMAL_CLOSURE, "").get(1, TimeUnit.SECONDS) }
    runCatching { socket.abort() }
    failAll("the browser connection closed")
  }

  override fun onOpen(webSocket: WebSocket) {
    webSocket.request(1)
  }

  override fun onText(
    webSocket: WebSocket,
    data: CharSequence,
    last: Boolean,
  ): CompletionStage<*>? {
    partial.append(data)
    if (last) {
      val text = partial.toString()
      partial.setLength(0)
      runCatching { dispatch(text) }
    }
    webSocket.request(1)
    return null
  }

  override fun onClose(webSocket: WebSocket, statusCode: Int, reason: String): CompletionStage<*>? {
    gone()
    return null
  }

  override fun onError(webSocket: WebSocket, error: Throwable) {
    gone()
  }

  private fun gone() {
    if (closed) return
    closed = true
    failAll("the browser connection closed")
    onClose()
  }

  private fun failAll(message: String) {
    for (id in pending.keys.toList()) {
      pending.remove(id)?.completeExceptionally(IllegalStateException(message))
    }
  }

  private fun dispatch(text: String) {
    val json = Json.parseToJsonElement(text) as? JsonObject ?: return
    val id = (json["id"] as? JsonPrimitive)?.longOrNull
    if (id != null) {
      val future = pending.remove(id) ?: return
      val error = json["error"] as? JsonObject
      if (error != null) {
        future.completeExceptionally(
          CdpException((error["message"] as? JsonPrimitive)?.contentOrNull ?: "$error"),
        )
      } else {
        future.complete(json["result"] as? JsonObject ?: JsonObject(emptyMap()))
      }
      return
    }
    val method = (json["method"] as? JsonPrimitive)?.contentOrNull ?: return
    val params = json["params"] as? JsonObject ?: JsonObject(emptyMap())
    val sessionId = (json["sessionId"] as? JsonPrimitive)?.contentOrNull
    onEvent(method, params, sessionId)
  }

  /** A command the browser answered with an error. */
  class CdpException(message: String) : RuntimeException(message)

  companion object {
    const val DEFAULT_TIMEOUT_MS = 30_000L

    /**
     * Connects to [url], a browser's `ws://…/devtools/browser/…`. [onEvent] runs on the socket's
     * thread: it must not wait on a command's answer.
     */
    fun connect(
      url: String,
      onEvent: (method: String, params: JsonObject, sessionId: String?) -> Unit,
      onClose: () -> Unit = {},
    ): Cdp {
      val cdp = Cdp(onEvent, onClose)
      // The DevTools socket is on loopback: never through a configured proxy.
      val client = HttpClient.newBuilder().proxy(HttpClient.Builder.NO_PROXY).build()
      cdp.socket = client.newWebSocketBuilder().buildAsync(URI(url), cdp).get(10, TimeUnit.SECONDS)
      return cdp
    }
  }
}
