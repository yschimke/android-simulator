package ee.schimke.composeai.samples.pollserver

import androidx.compose.runtime.snapshots.Snapshot
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.RcDocumentHost
import ee.schimke.composeai.rccreation.bridge.rcDocumentHost
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.rcplayer.editstream.RcWireIndex
import io.ktor.http.ContentType
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.Application
import io.ktor.server.cio.CIO
import io.ktor.server.engine.embeddedServer
import io.ktor.server.request.receive
import io.ktor.server.request.receiveText
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondText
import io.ktor.server.routing.RoutingCall
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.routing
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The mocked backend's live polls. Each poll is a live RC document ([rcDocumentHost]) composed from
 * [PollCard], served over the RC stream's HTTP long-poll binding (rc-players
 * `docs/design/RC_STREAM_CHAT.md`):
 * - `GET /rc/{poll}.rc`: the newest version, whole;
 * - `GET /rc/{poll}/next?stream=&held=`: what a player holding `held` is missing, as
 *   length-prefixed stream frames, held open until there is something (204 when nothing changed);
 * - `POST /rc/{poll}/up`: the player's events (a tap on an option is host action `vote:<n>`).
 *
 * A script programs it, as it programs MockServer:
 * - `POST /control/polls` `{"id", "question", "options": [{"label", "votes"}]}` starts a poll;
 * - `POST /control/polls/{poll}/votes` `{"option", "count"}` adds other people's votes;
 * - `POST /control/polls/{poll}/close` closes it: the card recomposes to its results, and the
 *   stream ends with that version, `End(done)`;
 * - `GET /control/polls/{poll}` reads its state, including the `stream` id a card record names.
 */
@OptIn(ExperimentalRcCreationApi::class)
class PollServer(private val scope: CoroutineScope) {
  private class Live(val poll: Poll, val host: RcDocumentHost)

  private val polls = ConcurrentHashMap<String, Live>()

  fun start(poll: Poll): RcDocumentHost {
    polls[poll.id]?.let { error("poll ${poll.id} exists") }
    val host =
      scope.rcDocumentHost(
        // The composition's own display: a phone's card, in dp at density 1. The player lays the
        // document out at its own width.
        RemoteCreationDisplayInfo(360, 640, 160),
      ) {
        PollCard(poll)
      }
    polls[poll.id] = Live(poll, host)
    return host
  }

  fun poll(id: String): Poll? = polls[id]?.poll

  fun host(id: String): RcDocumentHost? = polls[id]?.host

  fun vote(id: String, option: Int, count: Int) {
    val poll = poll(id) ?: return
    Snapshot.withMutableSnapshot {
      if (!poll.closed.value && option in poll.labels.indices) {
        poll.votes[option] = poll.votes[option] + count
      }
    }
  }

  /** Closes the poll: its results layout is the final version, then the stream ends. */
  suspend fun close(id: String) {
    val live = polls[id] ?: return
    Snapshot.withMutableSnapshot { live.poll.closed.value = true }
    live.host.finish()
  }

  fun state(id: String): String? {
    val live = polls[id] ?: return null
    val poll = live.poll
    return Snapshot.withMutableSnapshot {
        buildJsonObject {
          put("id", poll.id)
          put("stream", live.host.stream.toULong().toString())
          put("closed", poll.closed.value)
          poll.voted.value?.let { put("voted", it) }
          put(
            "options",
            buildJsonArray {
              poll.labels.forEachIndexed { i, label ->
                add(
                  buildJsonObject {
                    put("label", label)
                    put("votes", poll.votes[i])
                  },
                )
              }
            },
          )
        }
      }
      .toString()
  }
}

fun Application.pollRoutes(server: PollServer) {
  routing {
    get("/rc/{file}") {
      val file = call.parameters["file"]!!
      val host = server.host(file.removeSuffix(".rc")) ?: return@get call.notFound()
      val bytes = host.latest() ?: return@get call.notFound()
      call.respondBytes(bytes, ContentType.Application.OctetStream)
    }
    get("/rc/{poll}/next") {
      val host = server.host(call.parameters["poll"]!!) ?: return@get call.notFound()
      val q = call.request.queryParameters
      val messages =
        host.next(
          held = q["held"]?.toULongOrNull()?.toLong() ?: 0L,
          stream = q["stream"]?.toULongOrNull()?.toLong() ?: 0L,
          // Under MockServer's own timeouts, which it forwards these through.
          timeoutMillis = q["wait"]?.toLongOrNull()?.coerceIn(0, 25_000) ?: 10_000,
        )
      // `Start` alone: nothing changed.
      if (messages.size == 1) call.respond(HttpStatusCode.NoContent)
      else
        call.respondBytes(
          RcStreamMessage.encodeFrames(messages),
          ContentType.Application.OctetStream,
        )
    }
    post("/rc/{poll}/up") {
      val host = server.host(call.parameters["poll"]!!) ?: return@post call.notFound()
      for (message in RcStreamMessage.decodeFrames(call.receive<ByteArray>())) {
        if (message is RcStreamMessage.Event) host.event(message.event)
      }
      call.respond(HttpStatusCode.NoContent)
    }
    post("/control/polls") {
      val body = Json.parseToJsonElement(call.receiveText()).jsonObject
      val options =
        (body["options"] as JsonArray).map {
          val option = it.jsonObject
          option.getValue("label").jsonPrimitive.content to
            (option["votes"]?.jsonPrimitive?.int ?: 0)
        }
      val id = body.getValue("id").jsonPrimitive.content
      server.start(Poll(id, body.getValue("question").jsonPrimitive.content, options))
      call.respondText(server.state(id)!!, ContentType.Application.Json, HttpStatusCode.Created)
    }
    get("/control/polls/{poll}") {
      val state = server.state(call.parameters["poll"]!!) ?: return@get call.notFound()
      call.respondText(state, ContentType.Application.Json)
    }
    post("/control/polls/{poll}/votes") {
      val id = call.parameters["poll"]!!
      val body = Json.parseToJsonElement(call.receiveText()).jsonObject
      server.vote(
        id,
        body.getValue("option").jsonPrimitive.int,
        body["count"]?.jsonPrimitive?.int ?: 1,
      )
      call.respondText(
        server.state(id) ?: return@post call.notFound(),
        ContentType.Application.Json,
      )
    }
    post("/control/polls/{poll}/close") {
      val id = call.parameters["poll"]!!
      server.close(id)
      call.respondText(
        server.state(id) ?: return@post call.notFound(),
        ContentType.Application.Json,
      )
    }
  }
}

private suspend fun RoutingCall.notFound() = respond(HttpStatusCode.NotFound)

/** `poll-server [port]`: serves on 127.0.0.1, port 8090 by default. */
fun main(args: Array<String>) {
  val port = args.firstOrNull()?.toInt() ?: 8090
  val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
  val server = PollServer(scope)
  embeddedServer(CIO, port = port, host = "127.0.0.1") { pollRoutes(server) }
    .also { println("poll-server: http://127.0.0.1:$port") }
    .start(wait = true)
}

/** The content hash a player names as `held`, for tests and logs. */
internal fun hashOf(bytes: ByteArray): Long = RcWireIndex.of(bytes).contentHash64
