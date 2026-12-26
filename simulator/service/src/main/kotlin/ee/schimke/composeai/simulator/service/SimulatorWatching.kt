package ee.schimke.composeai.simulator.service

import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.cancel
import kotlinx.coroutines.cancelChildren
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A session other people watch: whoever started it makes a link, and those who open it see its
 * screens and where they are touched, and nothing else.
 *
 * The link's token is neither the session's secret nor an agent's ([SimulatorSharing]): no route
 * but [serveSimulatorWatcher]'s takes it, and that socket has no way to send a command. So what a
 * watcher may do is what that one function does, not a list of refusals. It lasts as long as the
 * session or until [stop].
 */
internal class SimulatorWatching {
  /** One watcher's socket: [name] is their account if they are signed in, for the sharer to see. */
  class Watcher(
    val name: String?,
    val deliver: (String) -> Unit,
    val stop: () -> Unit,
  )

  enum class Joined {
    YES,
    FULL,
    REFUSED,
  }

  @Volatile private var token: String? = null
  private val watchers: MutableSet<Watcher> = ConcurrentHashMap.newKeySet()

  val shared: Boolean
    get() = token != null

  /** The link's token, made on the first call and the same until [stop]. */
  @Synchronized
  fun invite(): String = token ?: SimulatorSessions.token(TOKEN_BYTES).also { token = it }

  /** Ends the invitation: the link stops working and those watching are let go. */
  @Synchronized
  fun stop() {
    token = null
    val gone = watchers.toList()
    watchers.clear()
    gone.forEach { runCatching { it.stop() } }
  }

  fun admits(token: String?): Boolean {
    val mine = this.token ?: return false
    return token != null && MessageDigest.isEqual(mine.toByteArray(), token.toByteArray())
  }

  /** [watcher] is here, by [token]; checked together, so that none slips in as sharing stops. */
  @Synchronized
  fun join(watcher: Watcher, token: String?): Joined {
    if (!admits(token)) return Joined.REFUSED
    if (watchers.size >= MAX_WATCHERS) return Joined.FULL
    watchers += watcher
    return Joined.YES
  }

  fun leave(watcher: Watcher) {
    watchers -= watcher
  }

  fun isHere(watcher: Watcher): Boolean = watcher in watchers

  val isEmpty: Boolean
    get() = watchers.isEmpty()

  /**
   * An `input` event for the watchers, on [device]: where a tap or a swipe landed and whose it was.
   * Not a key, a setting or what a tap's selector named; those are for the person and their agent.
   */
  fun input(device: SimulatorDevice, event: Map<String, JsonElement>) {
    if ((event["cmd"] as? JsonPrimitive)?.contentOrNull !in POINTER) return
    val message = buildJsonObject {
      put("type", "event")
      put("device", device.id)
      put("event", JsonObject(event.filterKeys { it in POINTER_FIELDS }))
    }
      .toString()
    watchers.forEach { runCatching { it.deliver(message) } }
  }

  /** `watchers`, as the page of who started the session is sent it whenever it changes. */
  fun message(): String = buildJsonObject {
    put("type", "watchers")
    put("shared", shared)
    put(
      "watchers",
      buildJsonArray {
        watchers.mapNotNull { it.name }.distinct().sorted().forEach { add(JsonPrimitive(it)) }
      },
    )
    // Those who are not signed in, one for each page.
    put("anonymous", watchers.count { it.name == null })
  }
    .toString()

  companion object {
    /** The most sockets watching one session: each is sent every frame. */
    const val MAX_WATCHERS = 20
    private const val TOKEN_BYTES = 32
    private val POINTER = setOf("tap", "longPress", "swipe")
    private val POINTER_FIELDS =
      setOf("event", "by", "name", "cmd", "x", "y", "x1", "y1", "x2", "y2", "display")
  }
}

/** The link that lets others watch a session. */
@Serializable
data class SimulatorWatchLinkV1(
  val schema: String = "compose-preview/simulator-watch-link/v1",
  /**
   * Relative to this service's origin: the token is in the fragment, which a browser, a proxy's log
   * or a chat's link preview never sends or sees.
   */
  val path: String,
)

/**
 * A watcher's socket. Server → client: `stage` (its name and label), `lane` (the app's [title],
 * each device's size and shape), binary frames as [binaryFramePacket] has them, `event` (pointer
 * input alone) and `ended`. Client → server: `{"type":"frameAck","seq":…}`, which paces the frames,
 * `{"type":"visibility","visible":false}`, which stops them, and what asks for them as video: a
 * `hello` with its `codecs`, and `{"type":"requestFrame","video":"phone"}`. Anything else is
 * ignored.
 *
 * It only looks: it does not attach to the session, so it neither wakes one that sleeps nor keeps
 * one going that its person has left.
 */
internal suspend fun DefaultWebSocketServerSession.serveSimulatorWatcher(
  sessions: SimulatorSessions,
  session: SimulatorSessions.Session,
  token: String?,
  name: String?,
  title: String,
) {
  val watching = session.sharing.watching
  val events = Channel<String>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  val stopped = Channel<Unit>(Channel.CONFLATED)
  val wake = Channel<Unit>(Channel.CONFLATED)
  val visible = AtomicBoolean(true)
  // A client that stops answering is tried again after a while, not left for good.
  val window = FrameWindow(session.devices.size + 1, WATCH_ACK_TIMEOUT_MILLIS)
  val video = ClientVideo(sessions, session)
  val watcher =
    SimulatorWatching.Watcher(
      name,
      deliver = { events.trySend(it) },
      stop = { stopped.trySend(Unit) },
    )
  when (watching.join(watcher, token)) {
    SimulatorWatching.Joined.YES -> {}
    SimulatorWatching.Joined.REFUSED -> return refuseWatcher(WATCH_UNKNOWN, WATCH_UNKNOWN_REASON)
    SimulatorWatching.Joined.FULL ->
      return refuseWatcher(
        "simulator_watch_full",
        "${SimulatorWatching.MAX_WATCHERS} people are watching already",
      )
  }
  try {
    coroutineScope {
      launch { for (e in events) send(Frame.Text(e)) }
      launch {
        stopped.receive()
        refuseWatcher("simulator_share_stopped", "the person stopped sharing this session")
        // At once, not when the client answers the close: nothing more of the session is sent.
        this@coroutineScope.cancel()
      }
      launch {
        var lastStage: SimulatorStage? = null
        var lastLane: Int? = null
        var said: String? = null
        val sent = HashMap<Pair<SimulatorDevice, Int?>, Long>()
        suspend fun show(frame: SimulatorSessions.Frame) {
          val key = frame.device to frame.display
          // Taken before sharing stopped, perhaps, and then not theirs to see.
          if (sent[key] == frame.seq || !watching.isHere(watcher)) return
          send(Frame.Binary(true, binaryFramePacket(frame)))
          sent[key] = frame.seq
          window.sent(frame, System.currentTimeMillis())
        }
        while (isActive) {
          val tickStart = System.currentTimeMillis()
          val stage = session.stage
          val saying = watchStage(session, stage)
          if (saying != said) send(Frame.Text(saying))
          said = saying
          if (stage.ended) break
          // Asleep, its last screens stand; a page opened then still shows them.
          val shown = stage in WATCHED_STAGES
          val lane = session.laneVersion.get()
          if (shown && (lane != lastLane || lastStage !in WATCHED_STAGES)) {
            send(Frame.Text(watchLane(session, title)))
            lastLane = lane
            sent.clear()
          }
          lastStage = stage
          if (shown && visible.get() && !window.full(tickStart)) {
            for (device in session.devices) {
              for (side in listOf(null) + sessions.sideDisplays(session, device).map { it.id }) {
                val units = video.units(device, side)
                units?.forEach { show(it) }
                // A page that has no picture yet needs one, though the screen it opened on rests.
                if (units != null && (units.isNotEmpty() || device to side in sent)) continue
                val format =
                  if (units == null && sessions.isActive(session, device)) "jpeg" else "png"
                withContext(Dispatchers.IO) {
                    runCatching {
                      if (side == null) sessions.frame(session, device, format = format)
                      else sessions.sideFrame(session, device, side, format = format)
                    }
                      .getOrNull()
                  }
                  ?.let { show(it) }
              }
            }
          }
          val interval =
            if (stage == SimulatorStage.LIVE) sessions.frameIntervalFor(session)
            else WATCH_IDLE_MILLIS
          val waitMs = interval - (System.currentTimeMillis() - tickStart)
          withTimeoutOrNull(waitMs.coerceAtLeast(1)) { wake.receive() }
        }
        refuseWatcher(session.failureCode ?: "simulator_session_ended", "the session ended")
      }
      for (incoming in incoming) {
        val text = (incoming as? Frame.Text)?.readText() ?: continue
        if (text.length > MAX_WATCH_MESSAGE) continue
        val message =
          runCatching { SIM_JSON.parseToJsonElement(text).jsonObject }.getOrNull() ?: continue
        when ((message["type"] as? JsonPrimitive)?.contentOrNull) {
          "frameAck" -> {
            val seq = (message["seq"] as? JsonPrimitive)?.longOrNull ?: continue
            window.acked(seq)
            wake.trySend(Unit)
          }
          "hello" -> video.hello(message, binary = true)
          "requestFrame" -> video.restarts(message)
          "visibility" -> {
            visible.set((message["visible"] as? JsonPrimitive)?.booleanOrNull ?: true)
            wake.trySend(Unit)
          }
        }
      }
      coroutineContext[Job]?.cancelChildren()
    }
  } catch (_: CancellationException) {
    // Closed; the session is as it was.
  } finally {
    watching.leave(watcher)
    events.close()
    stopped.close()
    wake.close()
  }
}

/** Tells a watcher's page why it sees nothing (more), and closes its socket. */
internal suspend fun DefaultWebSocketServerSession.refuseWatcher(code: String, reason: String) {
  send(
    Frame.Text(
      buildJsonObject {
        put("type", "ended")
        put("code", code)
        put("reason", reason)
      }
        .toString(),
    ),
  )
  close(CloseReason(CloseReason.Codes.NORMAL, code))
}

private fun watchStage(session: SimulatorSessions.Session, stage: SimulatorStage): String =
  buildJsonObject {
    put("type", "stage")
    put("stage", stage.id)
    put("label", session.status(session.createdAtMillis).label)
  }
  .toString()

private fun watchLane(session: SimulatorSessions.Session, title: String): String = buildJsonObject {
  put("type", "lane")
  put("title", title)
  put(
    "devices",
    JsonArray(
      session.devices.map { d ->
        buildJsonObject {
          put("device", d.id)
          session.displayOf(d)?.let {
            put("widthPx", it.widthPx)
            put("heightPx", it.heightPx)
            put("round", it.round)
          }
          session.displayLists[d]?.let { listed ->
            val main = session.viewDisplay[d] ?: listed.first().id
            put("display", main)
            put(
              "displays",
              JsonArray(
                listed
                  .filter { it.id != main }
                  .map {
                    buildJsonObject {
                      put("id", it.id)
                      put("name", it.name)
                      put("widthPx", it.widthPx)
                      put("heightPx", it.heightPx)
                    }
                  },
              ),
            )
          }
        }
      },
    ),
  )
}
  .toString()

internal const val WATCH_UNKNOWN = "simulator_session_unknown"
internal const val WATCH_UNKNOWN_REASON = "the session ended, or its link was turned off"
private val WATCHED_STAGES =
  setOf(SimulatorStage.LIVE, SimulatorStage.PAUSED, SimulatorStage.HIBERNATED)
private const val WATCH_ACK_TIMEOUT_MILLIS = 2_000L
private const val WATCH_IDLE_MILLIS = 250L
private const val MAX_WATCH_MESSAGE = 1024
