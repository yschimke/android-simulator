package ee.schimke.composeai.cli.simulator.remote

import java.io.BufferedReader
import java.io.File
import java.io.PrintStream
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionStage
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A session on a deployed simulator service behind the local `--control stdio` protocol, so what
 * drives a local simulator drives a remote one: the session daemon (`android-simulator start
 * --server …`, then `cmd`, `events`), the Python client, a scenario harness.
 *
 * Commands read from [input] (one JSON object a line) go to the session's socket and their replies
 * come back as `{"id":…,"ok":…,"result"|"error":…}` with the caller's own id. When the session goes
 * live it prints `launch` and one `ready` per device, as a local launch does, and the session's
 * events with their `device`. Two commands are answered here: `screenshot` with a `path` (or `out`)
 * writes the screen to that local file, as the local channel does, since the service never writes
 * host paths; and `quit` ends the session. Progress goes to [err], as a local simulator's logging
 * does. End of input ends the session.
 *
 * What a session may do is the service's to decide: the operator's token gets the operator tier, a
 * signed-in account the viewer tier (input and reading the screen). The `lane` event lists the
 * commands this session's tier may send.
 */
internal class RemoteBridge(
  private val server: RemoteServer,
  private val out: PrintStream,
  private val err: PrintStream,
  /** Shows the session's screens in a desktop window, with frames streamed and input sent. */
  private val window: Boolean = false,
  /** Leaves the session running when the bridge ends, for its page or another client. */
  private val keep: Boolean = false,
  /** How to reach the session: its socket, else REST ([Transport.AUTO]); or only one of them. */
  private val transport: Transport = Transport.AUTO,
  /** How often REST mode asks for the session's status, which also keeps it from being ended. */
  private val pollMillis: Long = 1_000,
) {
  enum class Transport {
    AUTO,
    SOCKET,
    REST,
  }

  private val nextWireId = AtomicLong(1)
  /** Wire id → the caller's id and device. */
  private val pending = ConcurrentHashMap<Long, Pair<JsonElement, String?>>()
  /** Commands read whose replies are not out yet. */
  private val owed = AtomicInteger(0)
  private val outLock = Any()
  private val ended = CountDownLatch(1)
  private val exitCode = AtomicInteger(0)
  private val live = AtomicBoolean(false)
  private val announced = AtomicBoolean(false)
  private val closing = AtomicBoolean(false)
  private val held = ArrayList<JsonObject>()
  @Volatile private var lastStage: String? = null
  @Volatile private var socket: WebSocket? = null
  @Volatile private var session: RemoteServer.Session? = null
  @Volatile private var packages: Map<String, String> = emptyMap()
  @Volatile private var viewer: RemoteViewer? = null
  /** No socket: commands go over REST, the stage is polled, and there are no events. */
  @Volatile private var rest = false

  /** Starts [appId] on the server, bridges [input] until it ends, and returns an exit status. */
  fun run(
    appId: String,
    mode: String?,
    version: String?,
    input: BufferedReader,
    /** A running session to join (a handoff from the web viewer) instead of starting one. */
    attach: RemoteServer.Session? = null,
  ): Int {
    // Joining a session needs only its secret: this machine may not be signed in.
    val app =
      (if (attach != null) runCatching { server.apps() }.getOrNull() else server.apps())
        ?.firstOrNull { it.string("appId") == appId }
    if (app == null && attach == null) {
      return fail("no app '$appId' you can start on ${server.baseUrl}" + appsHint())
    }
    packages =
      (app?.get("packages") as? JsonObject)
        ?.mapNotNull { (k, v) -> (v as? JsonPrimitive)?.contentOrNull?.let { k to it } }
        ?.toMap()
        .orEmpty()
    val modes =
      app?.get("modes")?.jsonArray?.mapNotNull { it.jsonPrimitive.contentOrNull }.orEmpty()
    if (attach == null && mode != null && mode !in modes) {
      return fail("$appId runs as ${modes.joinToString(", ")}, not $mode")
    }
    val started = attach ?: server.start(appId, mode, version)
    session = started
    Runtime.getRuntime().addShutdownHook(Thread { endSession() })
    err.println(
      "[remote] session ${started.id}: $appId (${started.mode}" +
        (started.version?.let { ", $it" } ?: "") +
        ") on ${server.baseUrl}, ${started.tier} tier",
    )
    emit(
      buildJsonObject {
        put("event", "remote")
        put("server", server.baseUrl)
        put("appId", started.appId)
        put("sessionId", started.id)
        put("mode", started.mode)
        put("tier", started.tier)
        started.version?.let { put("version", it) }
        put("devices", buildJsonArray { started.devices.forEach { add(JsonPrimitive(it)) } })
      },
    )
    if (transport != Transport.REST) {
      try {
        socket = server.openSocket(started, Listener())
      } catch (e: Exception) {
        val why = generateSequence<Throwable>(e) { it.cause }.last().message ?: e.toString()
        if (transport == Transport.SOCKET) {
          err.println("[remote] could not open the session's socket: $why")
          return 1
        }
        err.println(
          "[remote] could not open the session's socket ($why); a proxy that drops WebSocket " +
            "upgrades does this. Using REST: commands work, events do not.",
        )
      }
    }
    if (socket == null) {
      rest = true
      thread(name = "remote-poll", isDaemon = true) { poll() }
    } else
      send(
        buildJsonObject {
          put("type", "hello")
          started.agentName?.let { put("name", it) }
          put("binary", false)
          put("ack", window)
          put(
            "codecs",
            buildJsonArray {
              if (window) add(JsonPrimitive("jpeg"))
              add(JsonPrimitive("png"))
            },
          )
        },
      )
    // Headless, the session sends no frames, and pauses between commands as a hidden page's does.
    if (!window && !rest)
      send(
        buildJsonObject {
          put("type", "visibility")
          put("visible", false)
        },
      )

    thread(name = "remote-stdin", isDaemon = true) {
      try {
        while (true) {
          val line = input.readLine() ?: break
          if (line.isBlank()) continue
          handleInput(line)
        }
      } catch (_: Exception) {
        // stdin closed.
      }
      // Commands piped into someone's session: they are done, and answered, before it is left.
      if (attach != null) {
        val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(OWED_MILLIS)
        while (owed.get() > 0 && ended.count > 0 && System.nanoTime() < deadline) {
          Thread.sleep(OWED_POLL_MILLIS)
        }
      }
      finish(0, "input closed")
    }
    ended.await()
    endSession()
    viewer?.close()
    return exitCode.get()
  }

  private fun handleInput(line: String) {
    val command =
      runCatching { RemoteServer.parse(line).jsonObject }.getOrNull()
        ?: return emit(
          buildJsonObject {
            put("ok", false)
            put("error", "a command is one JSON object a line")
          },
        )
    val id = command["id"]
    val device = command.string("device")
    when (command.string("cmd")) {
      "quit" -> {
        reply(id, device, ok = true, body = "result" to JsonPrimitive("quit"))
        finish(0, "quit")
        return
      }
      "screenshot" -> {
        // The service gives a device's own screen as it is: another picture is not passed off as
        // the one asked for.
        val other = SCREENSHOT_OPTIONS.filter { key ->
          command[key]?.let { it != JsonNull && it.toString() !in listOf("0", "false") } == true
        }
        if (other.isNotEmpty()) {
          return reply(
            id,
            device,
            ok = false,
            body =
              "error" to
                JsonPrimitive(
                  "screenshot: a session on a server does not take ${other.joinToString(", ")}",
                ),
          )
        }
        val path = command.string("path") ?: command.string("out")
        if (path != null) {
          owed.incrementAndGet()
          answering("remote-screenshot") { screenshot(id, device, path) }
          return
        }
      }
    }
    owed.incrementAndGet()
    // Over REST, once the session has been live, a command goes straight on: the service wakes a
    // hibernated session for it and answers "resuming" until then, which restCommand waits out.
    if (!live.get() && !(rest && announced.get())) {
      var hold = false
      synchronized(held) {
        if (!live.get()) {
          held += command
          hold = true
        }
      }
      // Asleep: the session boots again (seconds), and its commands follow once it is live.
      if (hold) {
        if (announced.get()) send(buildJsonObject { put("type", "wake") })
        return
      }
    }
    forward(command)
  }

  /** [answer] on a thread of its own; its command is no longer [owed] a reply once it is done. */
  private fun answering(name: String, answer: () -> Unit) {
    thread(name = name, isDaemon = true) {
      try {
        answer()
      } finally {
        owed.decrementAndGet()
      }
    }
  }

  private fun forward(command: JsonObject) {
    if (command.string("cmd") == "screenshot") {
      // The service has no screenshot command: its route gives the picture, in the reply here as a
      // local simulator's is.
      answering("remote-screenshot") {
        screenshot(command["id"], command.string("device"), path = null)
      }
      return
    }
    if (rest) {
      answering("remote-command") { restCommand(command) }
      return
    }
    val wireId = nextWireId.getAndIncrement()
    command["id"]?.let { pending[wireId] = it to command.string("device") }
    val message =
      JsonObject(
        buildMap {
          putAll(command)
          put("type", JsonPrimitive("command"))
          // Fire-and-forget without an id, as the local channel's; the service answers only
          // failures of those.
          if ("id" in command) put("id", JsonPrimitive(wireId)) else remove("id")
        },
      )
    send(message)
    // No answer comes to one with no id.
    if ("id" !in command) owed.decrementAndGet()
  }

  private fun screenshot(id: JsonElement?, device: String?, path: String?) {
    val s = session ?: return
    try {
      val target = device ?: s.devices.firstOrNull() ?: error("name the device")
      val png = server.screenshot(s, target)
      val file = path?.let { File(it).absoluteFile }
      file?.parentFile?.mkdirs()
      file?.writeBytes(png)
      val (w, h) = pngSize(png)
      reply(
        id,
        device,
        ok = true,
        body =
          "result" to
            buildJsonObject {
              put("width", w)
              put("height", h)
              if (file != null) put("path", file.path)
              else put("png", Base64.getEncoder().encodeToString(png))
            },
      )
    } catch (e: Exception) {
      reply(id, device, ok = false, body = "error" to JsonPrimitive("screenshot: ${e.message}"))
    }
  }

  private fun onMessage(text: String) {
    val message = runCatching { RemoteServer.parse(text).jsonObject }.getOrNull() ?: return
    when (message.string("type")) {
      "stage" -> onStage(message)
      "lane" -> onLane(message)
      "frame" -> onFrame(message)
      "event" -> {
        val event = message["event"] as? JsonObject ?: return
        val device = message.string("device")
        emit(JsonObject(event + listOfNotNull(device?.let { "device" to JsonPrimitive(it) })))
      }
      "result" -> {
        val wireId = message["id"]?.jsonPrimitive?.longOrNull
        val caller = wireId?.let { pending.remove(it) }
        if (caller == null) {
          // A fire-and-forget command that failed.
          err.println("[remote] command refused: ${message["error"]}")
          return
        }
        val ok = message.bool("ok") == true
        reply(
          caller.first,
          caller.second,
          ok,
          if (ok) "result" to (message["result"] ?: JsonPrimitive(true))
          else "error" to (message["error"] ?: JsonPrimitive("failed")),
        )
        owed.decrementAndGet()
      }
      "ended" -> {
        val stage = message.string("stage") ?: "ended"
        val reason =
          listOfNotNull(message.string("code"), message.string("reason")).joinToString(": ")
        // An agent whose link was stopped: the session itself goes on without it.
        err.println("[remote] session ended ($stage)${if (reason.isEmpty()) "" else ": $reason"}")
        emit(
          buildJsonObject {
            put("event", "ended")
            put("stage", stage)
            message.string("code")?.let { put("code", it) }
            message.string("reason")?.let { put("reason", it) }
          },
        )
        finish(if (stage == "failed") 1 else 0, "ended", sessionGone = true)
      }
    }
  }

  private fun onStage(message: JsonObject) {
    val stage = message.string("stage") ?: return
    if (stage != lastStage) {
      lastStage = stage
      val ahead = message["queueAhead"]?.jsonPrimitive?.intOrNull
      val label = message.string("label")
      err.println(
        "[remote] $stage" + (label?.let { ": $it" } ?: "") + (ahead?.let { " ($it ahead)" } ?: ""),
      )
    }
    // A paused session wakes for a command by itself; anything else waits for it to be live.
    if (stage == "live" || stage == "paused") {
      if (announced.get()) flushHeld()
    } else {
      live.set(false)
    }
  }

  private fun flushHeld() {
    val flush =
      synchronized(held) {
        live.set(true)
        held.toList().also { held.clear() }
      }
    flush.forEach(::forward)
  }

  /** A lane's device, as the viewer draws it: its size, and its displays when it has several. */
  private fun screenOf(d: JsonObject): RemoteViewer.Screen? {
    val name = d.string("device") ?: return null
    return RemoteViewer.Screen(
      name,
      d["widthPx"]?.jsonPrimitive?.intOrNull ?: 0,
      d["heightPx"]?.jsonPrimitive?.intOrNull ?: 0,
      d.bool("round") == true,
      displays =
        d["displays"]?.jsonArray.orEmpty().mapNotNull { e ->
          val o = e as? JsonObject ?: return@mapNotNull null
          RemoteViewer.ShownDisplay(
            o["id"]?.jsonPrimitive?.intOrNull ?: return@mapNotNull null,
            o.string("name").orEmpty(),
            o["widthPx"]?.jsonPrimitive?.intOrNull ?: 0,
            o["heightPx"]?.jsonPrimitive?.intOrNull ?: 0,
          )
        },
      display = d["display"]?.jsonPrimitive?.intOrNull,
    )
  }

  private fun onLane(message: JsonObject) {
    val devices = message["devices"]?.jsonArray?.mapNotNull { it as? JsonObject }.orEmpty()
    viewer?.lane(devices.mapNotNull(::screenOf))
    if (announced.compareAndSet(false, true)) {
      val names = devices.mapNotNull { it.string("device") }
      emit(
        buildJsonObject {
          put("event", "launch")
          put("apps", buildJsonArray { names.forEach { add(JsonPrimitive(it)) } })
          put("remote", true)
        },
      )
      for (d in devices) {
        val name = d.string("device") ?: continue
        emit(
          buildJsonObject {
            put("event", "ready")
            put("device", name)
            packages[name]?.let { put("package", it) }
            d["widthPx"]?.let { put("width", it) }
            d["heightPx"]?.let { put("height", it) }
            d["round"]?.let { put("round", it) }
            put("remote", true)
            message["commands"]?.let { put("commands", it) }
          },
        )
      }
      if (window) {
        viewer =
          RemoteViewer.open(
            title = "${session?.appId} - ${server.baseUrl.substringAfter("://")}",
            devices = devices.mapNotNull(::screenOf),
            launcher = message.bool("launcher") == true,
            commands =
              message["commands"]
                ?.jsonArray
                ?.mapNotNull { it.jsonPrimitive.contentOrNull }
                ?.toSet()
                .orEmpty(),
            send = ::send,
            onClose = { finish(0, "window closed") },
            openInBrowser = ::openInBrowser,
          )
      }
    } else {
      emit(
        buildJsonObject {
          put("event", "remote")
          put("stage", "live")
        },
      )
    }
    flushHeld()
  }

  private fun onFrame(message: JsonObject) {
    val device = message.string("device") ?: return
    val data = message.string("dataBase64") ?: return
    message["seq"]?.let { seq ->
      send(
        buildJsonObject {
          put("type", "frameAck")
          put("seq", seq)
        },
      )
    }
    val bytes = runCatching { Base64.getDecoder().decode(data) }.getOrNull() ?: return
    viewer?.frame(device, bytes)
  }

  /**
   * One command over `POST …/commands`, answered with the caller's own id. A session waking from
   * hibernation answers "resuming": asked again until it is live, for up to a minute.
   */
  private fun restCommand(command: JsonObject) {
    val s = session ?: return
    val id = command["id"]
    val device = command.string("device")
    val body = JsonObject(command - "id" - "type")
    val deadline = System.currentTimeMillis() + 60_000
    while (true) {
      val answer =
        try {
          server.command(s, body)
        } catch (e: Exception) {
          reply(id, device, ok = false, body = "error" to JsonPrimitive("${e.message}"))
          return
        }
      val ok = answer.bool("ok") == true
      val error = answer["error"]
      val resuming =
        !ok &&
          (error as? JsonPrimitive)?.contentOrNull?.let { "resuming" in it || "not live" in it } ==
            true
      if (resuming && System.currentTimeMillis() < deadline && ended.count > 0) {
        Thread.sleep(1_000)
        continue
      }
      if (id == null && !ok) err.println("[remote] command refused: $error")
      reply(
        id,
        device,
        ok,
        if (ok) "result" to (answer["result"] ?: JsonPrimitive(true))
        else "error" to (error ?: JsonPrimitive("failed")),
      )
      return
    }
  }

  /**
   * REST mode's stand-in for the socket: the stage as it changes, `launch`/`ready` once live, and
   * the end. Each status request also counts as the session being used, so it is not ended for
   * having no viewer; with a window, the screens are fetched as screenshots.
   */
  private fun poll() {
    val s = session ?: return
    var lastShot = 0L
    while (ended.count > 0) {
      val status =
        try {
          server.status(s)
        } catch (e: RemoteServer.RemoteException) {
          if (e.status == 404) {
            onMessage(
              buildJsonObject {
                put("type", "ended")
                put("stage", "closed")
              }
                .toString(),
            )
            return
          }
          null
        } catch (_: Exception) {
          null
        }
      if (status != null) {
        val stage = status.string("stage")
        onStage(status)
        when {
          stage == "failed" || stage == "closed" || stage == "ended" -> {
            onMessage(
              buildJsonObject {
                put("type", "ended")
                put("stage", stage)
                status.string("code")?.let { put("code", it) }
                status.string("reason")?.let { put("reason", it) }
              }
                .toString(),
            )
            return
          }
          stage == "live" && !announced.get() -> {
            val displays = status["displays"] as? JsonObject
            onLane(
              buildJsonObject {
                put("type", "lane")
                put(
                  "devices",
                  buildJsonArray {
                    for (d in s.devices) {
                      val display = displays?.get(d) as? JsonObject
                      add(
                        buildJsonObject {
                          put("device", d)
                          display?.get("widthPx")?.let { put("widthPx", it) }
                          display?.get("heightPx")?.let { put("heightPx", it) }
                          display?.get("round")?.let { put("round", it) }
                        },
                      )
                    }
                  },
                )
              },
            )
          }
        }
      }
      val v = viewer
      val now = System.currentTimeMillis()
      if (v != null && live.get() && now - lastShot >= VIEWER_POLL_MILLIS) {
        lastShot = now
        for (d in s.devices) runCatching { v.frame(d, server.screenshot(s, d)) }
        Thread.sleep(VIEWER_POLL_MILLIS)
      } else {
        Thread.sleep(
          if (announced.get()) pollMillis.coerceAtLeast(KEEPALIVE_MILLIS) else pollMillis,
        )
      }
    }
  }

  private fun reply(
    id: JsonElement?,
    device: String?,
    ok: Boolean,
    body: Pair<String, JsonElement>,
  ) {
    if (id == null && ok) return
    emit(
      JsonObject(
        buildMap {
          device?.let { put("device", JsonPrimitive(it)) }
          id?.let { put("id", it) }
          put("ok", JsonPrimitive(ok))
          put(body.first, body.second)
        },
      ),
    )
  }

  private fun emit(line: JsonObject) {
    synchronized(outLock) {
      out.println(line.toString())
      out.flush()
    }
  }

  private fun send(message: JsonObject) {
    if (rest) {
      // The viewer's input, fire-and-forget; nothing else a socket takes has a REST route.
      if (message.string("type") == "command") restCommand(message)
      return
    }
    val ws = socket ?: return
    synchronized(this) {
      // One text at a time: the socket refuses a send while another is under way.
      runCatching { ws.sendText(message.toString(), true).get(30, TimeUnit.SECONDS) }
        .onFailure { err.println("[remote] could not send: ${it.message}") }
    }
  }

  private fun finish(code: Int, why: String, sessionGone: Boolean = false) {
    if (ended.count == 0L) return
    if (sessionGone) closing.set(true)
    if (code != 0) exitCode.set(code)
    err.println("[remote] closing: $why")
    ended.countDown()
  }

  /**
   * Continue in the browser: the same session, joined there by a one-time code (`?attach=`), while
   * this window stays on it too.
   */
  /** Set once the session went to the browser ([openInBrowser]), which then keeps it. */
  @Volatile private var handedOff = false

  private fun openInBrowser() {
    val s = session ?: return
    thread(name = "remote-handoff", isDaemon = true) {
      runCatching {
        val code = server.handoff(s, "stream").string("code")!!
        fun enc(v: String) = java.net.URLEncoder.encode(v, Charsets.UTF_8)
        // A PR build's session (`build:<id>`) has its viewer at /b/<id>, an app's at /simulator.
        val page =
          if (s.appId.startsWith("build:")) "/b/${enc(s.appId.removePrefix("build:"))}"
          else "/simulator/${enc(s.appId)}"
        val url = "${server.baseUrl}$page?attach=${enc(code)}"
        java.awt.Desktop.getDesktop().browse(java.net.URI(url))
        // The browser has it now: closing this window must not end it there.
        handedOff = true
      }
        .onFailure {
          err.println("[remote] could not open the session in the browser: ${it.message}")
        }
    }
  }

  private fun endSession() {
    if (!closing.compareAndSet(false, true)) return
    runCatching { socket?.sendClose(WebSocket.NORMAL_CLOSURE, "done")?.get(5, TimeUnit.SECONDS) }
    val s = session ?: return
    if (keep || handedOff) {
      err.println("[remote] leaving session ${s.id} running")
      return
    }
    runCatching { server.end(s) }
      .onFailure { err.println("[remote] could not end ${s.id}: ${it.message}") }
  }

  private fun fail(message: String): Int {
    err.println("[remote] $message")
    return 1
  }

  private fun appsHint(): String {
    val ids = runCatching { server.apps().mapNotNull { it.string("appId") } }.getOrNull().orEmpty()
    return when {
      ids.isNotEmpty() -> "; apps you can start: ${ids.joinToString(", ")}"
      server.auth == RemoteAuth.Anonymous ->
        "; sign in first: android-simulator remote login --server ${server.baseUrl}"
      else -> ""
    }
  }

  private inner class Listener : WebSocket.Listener {
    private val text = StringBuilder()

    override fun onText(
      webSocket: WebSocket,
      data: CharSequence,
      last: Boolean,
    ): CompletionStage<*>? {
      text.append(data)
      if (last) {
        val message = text.toString()
        text.setLength(0)
        runCatching { onMessage(message) }
          .onFailure { err.println("[remote] bad message: ${it.message}") }
      }
      webSocket.request(1)
      return null
    }

    override fun onBinary(
      webSocket: WebSocket,
      data: ByteBuffer,
      last: Boolean,
    ): CompletionStage<*>? {
      webSocket.request(1)
      return null
    }

    override fun onClose(
      webSocket: WebSocket,
      statusCode: Int,
      reason: String,
    ): CompletionStage<*>? {
      finish(if (closing.get()) 0 else 1, "socket closed ($statusCode $reason)", sessionGone = true)
      return CompletableFuture.completedFuture(null)
    }

    override fun onError(webSocket: WebSocket, error: Throwable) {
      err.println("[remote] socket failed: ${error.message}")
      finish(1, "socket failed")
    }
  }

  companion object {
    /** REST mode: a window's screens are refreshed this often. */
    private const val VIEWER_POLL_MILLIS = 300L
    /** REST mode: a live session's status, often enough to keep it from being abandoned. */
    private const val KEEPALIVE_MILLIS = 15_000L
    /** How long commands still running are waited for once their input has ended. */
    private const val OWED_MILLIS = 60_000L
    private const val OWED_POLL_MILLIS = 20L
    /** What a local simulator's `screenshot` takes that the service's does not. */
    private val SCREENSHOT_OPTIONS = listOf("vision", "radius", "display", "square", "app")

    /** A PNG's width and height, from its IHDR; zeros for anything else. */
    fun pngSize(png: ByteArray): Pair<Int, Int> {
      if (png.size < 24 || png[1] != 'P'.code.toByte()) return 0 to 0
      fun int(at: Int) =
        ((png[at].toInt() and 0xff) shl 24) or
          ((png[at + 1].toInt() and 0xff) shl 16) or
          ((png[at + 2].toInt() and 0xff) shl 8) or
          (png[at + 3].toInt() and 0xff)
      return int(16) to int(20)
    }
  }
}
