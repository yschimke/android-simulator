package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.scenario.SessionInputs
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * Who a request to a session comes from: the person who started it (its secret) or an agent they
 * invited ([SimulatorSharing], its token). One per socket, and one per REST request.
 */
internal class SimulatorActor(
  val agent: Boolean,
  /** The agent's token, checked again for each command: stopped sharing stops it at once. */
  internal val token: String? = null,
  name: String? = null,
) {
  /** What an agent calls itself, for the person to see; a socket's comes with its `hello`. */
  @Volatile
  var name: String? = cleanName(name)
    set(value) {
      field = cleanName(value)
    }

  companion object {
    private const val MAX_NAME = 40

    /** [name] as a page may show it: one short line of printable text. */
    fun cleanName(name: String?): String? =
      name
        ?.filter { !it.isISOControl() && Character.getType(it) != Character.FORMAT.toInt() }
        ?.trim()
        ?.take(MAX_NAME)
        ?.ifEmpty { null }
  }
}

/**
 * A session shared with an agent: the person looking at it makes a link, and an agent that has it
 * drives the same devices while they carry on.
 *
 * The link's token is not the session's secret. It lasts as long as the session or until the person
 * stops sharing, and it never does more than they can: the session's own tier, without ending the
 * session, handing it over, inviting others, or answering for the person ([refusal]).
 *
 * Each side is told what the other does ([input]): a tap, a swipe, a key, by whom.
 */
internal class SimulatorSharing(private val clock: () -> Long = System::currentTimeMillis) {
  private class Member(val deliver: (String) -> Unit, val stop: () -> Unit)

  @Volatile private var token: String? = null
  private val members = ConcurrentHashMap<SimulatorActor, Member>()
  /** Agents that use REST alone, by name: when each last asked for something. */
  private val callers = ConcurrentHashMap<String, Long>()
  private val inputs = SessionInputs(clock)

  /** Its other link, for people who only watch. */
  val watching = SimulatorWatching()

  val shared: Boolean
    get() = token != null

  /** The session's token for an agent, made on the first call and the same until [stop]. */
  @Synchronized
  fun invite(): String = token ?: SimulatorSessions.token(TOKEN_BYTES).also { token = it }

  /** Ends the invitation: its token stops working and the agents that used it are let go. */
  fun stop() {
    synchronized(this) { token = null }
    callers.clear()
    members.filterKeys { it.agent }.values.forEach { runCatching { it.stop() } }
  }

  fun admits(token: String?): Boolean {
    val mine = this.token ?: return false
    return token != null && MessageDigest.isEqual(mine.toByteArray(), token.toByteArray())
  }

  /** A socket's client: [deliver] sends it a message, [stop] lets an agent go. */
  fun join(actor: SimulatorActor, deliver: (String) -> Unit, stop: () -> Unit) {
    members[actor] = Member(deliver, stop)
    // Stopped between the socket's own check and now.
    if (actor.agent && !admits(actor.token)) stop()
  }

  fun leave(actor: SimulatorActor) {
    members.remove(actor)
  }

  /** An agent's REST request: it is here for [CALLER_MILLIS] after each. */
  fun called(actor: SimulatorActor) {
    if (actor.agent && callers.size < MAX_CALLERS) callers[actor.name ?: AGENT] = clock()
  }

  /** The agents here now, by name. */
  fun agents(): List<String> {
    val since = clock() - CALLER_MILLIS
    callers.entries.removeIf { it.value < since }
    return (members.keys.filter { it.agent && admits(it.token) }.map { it.name ?: AGENT } +
        callers.keys)
      .distinct()
      .sorted()
  }

  /** `agents`, as a person's page is sent it whenever it changes. */
  fun message(): String = buildJsonObject {
    put("type", "agents")
    put("shared", shared)
    put("agents", buildJsonArray { agents().forEach { add(JsonPrimitive(it)) } })
  }
    .toString()

  /** Why [actor] may not send [message], whatever the session's tier; null when it may. */
  fun refusal(actor: SimulatorActor?, message: JsonObject): String? {
    if (actor?.agent != true) return null
    if (revoked(actor)) return REVOKED
    if (
      message.text("cmd") == SimulatorHostApprovals.COMMAND &&
        listOf("allow", "deny", "forget").any { it in message }
    ) {
      return "which hosts the app may reach is for the person at the page to answer"
    }
    return null
  }

  /**
   * [actor] did [message] on [device], with [result]: tells the others, as an `input` event. An
   * agent's input goes to everyone else; a person's to the agents, who cannot see their hand. Those
   * [watching] are shown where either pointed.
   */
  fun input(
    actor: SimulatorActor,
    device: SimulatorDevice,
    message: JsonObject,
    result: JsonElement?,
  ) {
    val others = members.filterKeys {
      it !== actor && if (it.agent) admits(it.token) else actor.agent
    }
    if (others.isEmpty() && watching.isEmpty) return
    val done =
      inputs.describe(
        // By who, not by actor: a REST client's touches come in requests of their own.
        if (actor.agent) "agent ${actor.name}" else "person",
        device.id,
        message,
        result as? JsonObject,
      ) ?: return
    val input = buildMap {
      put("event", JsonPrimitive("input"))
      put("by", JsonPrimitive(if (actor.agent) "agent" else "person"))
      if (actor.agent) put("name", JsonPrimitive(actor.name ?: AGENT))
      putAll(done)
    }
    watching.input(device, input)
    val event = buildJsonObject {
      put("type", "event")
      put("device", device.id)
      put("event", JsonObject(input))
    }
      .toString()
    others.values.forEach { runCatching { it.deliver(event) } }
  }

  /**
   * Whether [actor] is an agent the person has stopped sharing with. Asked again after anything
   * that takes a while: what it read since is not the agent's to see.
   */
  fun revoked(actor: SimulatorActor?): Boolean = actor?.agent == true && !admits(actor.token)

  companion object {
    const val AGENT = "Agent"
    const val REVOKED = "the person stopped sharing this session"
    private const val TOKEN_BYTES = 32
    private const val MAX_CALLERS = 32
    /** A REST agent is shown as here this long after its last request. */
    private const val CALLER_MILLIS = 60_000L

    private fun JsonObject.text(key: String) = (this[key] as? JsonPrimitive)?.contentOrNull
  }
}

/** The link that shares a session with an agent. */
@Serializable
data class SimulatorAgentLinkV1(
  val schema: String = "compose-preview/simulator-agent-link/v1",
  /**
   * Relative to this service's origin: the token is in the fragment, which a browser, a proxy's log
   * or a chat's link preview never sends or sees.
   */
  val path: String,
  /** Whether the agent can read the app's log. */
  val logs: Boolean,
)

/** `GET /agent`: what an agent handed a link does with it. The link's own parts are its to read. */
internal val SIMULATOR_AGENT_GUIDE =
  """
  |# A shared Android session
  |
  |Someone is looking at a running Android app in this simulator and gave you a link to drive the
  |same session. What you do appears on their screen, and they can use the app at the same time.
  |
  |The link is  https://<host>/agent#<session>.<token>  and the token is a secret: do not post it.
  |
  |## With the android-simulator tools (best)
  |
  |  MCP tool:  simulator_attach {"link": "<the link>"}   then simulator_command, simulator_screenshot, simulator_logs
  |  Command:   android-simulator remote attach '<the link>'   JSON commands on stdin, events on stdout
  |
  |## With HTTP alone
  |
  |  LINK='<the link>'
  |  HOST="${'$'}{LINK%%/agent#*}"; KEY="${'$'}{LINK##*#}"
  |  API="${'$'}HOST$SIMULATOR_API/sessions/${'$'}{KEY%%.*}"
  |  H="$SIMULATOR_SECRET_HEADER: ${'$'}{KEY#*.}"; N="$SIMULATOR_AGENT_NAME_HEADER: <your name>"
  |
  |  curl -H "${'$'}H" -H "${'$'}N" "${'$'}API"                                  # stage, devices, sizes
  |  curl -H "${'$'}H" -H "${'$'}N" "${'$'}API/screenshot?device=phone" -o s.png  # what is on screen
  |  curl -H "${'$'}H" -H "${'$'}N" "${'$'}API/commands" -d '{"cmd":"hierarchy","flat":true}'
  |  curl -H "${'$'}H" -H "${'$'}N" "${'$'}API/commands" -d '{"cmd":"tap","text":"Sign in"}'
  |  curl -H "${'$'}H" -H "${'$'}N" "${'$'}API/commands" -d '{"cmd":"tap","x":270,"y":480}'
  |  curl -H "${'$'}H" -H "${'$'}N" "${'$'}API/commands" -d '{"cmd":"text","text":"hello"}'
  |  curl -H "${'$'}H" -H "${'$'}N" "${'$'}API/commands" -d '{"cmd":"logcat","op":"dump","tail":200}'
  |
  |Other commands: swipe {x1,y1,x2,y2}, longPress, key {"key":"ENTER"}, back, home, rotate, uimode,
  |find, wait {"until":"still"}. Add "device":"watch" when there is more than one device. A command
  |this session does not allow says so.
  |
  |You cannot end the session, share it further, or approve network hosts: ask the person. They can
  |stop sharing at any time, after which the token answers 404.
  |"""
    .trimMargin()
