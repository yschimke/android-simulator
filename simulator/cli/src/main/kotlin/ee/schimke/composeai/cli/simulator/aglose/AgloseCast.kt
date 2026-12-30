package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.aglose.AgloseGoogle.Companion.play
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Google Cast (`cast`): the receivers on the network, the app's session with one, and what it
 * plays. apksim's receiver keeps time and fetches nothing; its volume is there with a session only.
 */
internal class AgloseCast(private val app: () -> AgloseApp) {
  fun handle(request: JsonObject): JsonObject {
    val name = NAMES.firstNotNullOfOrNull(request::string)
    val action = request.string("action")
    when (val asked = action?.lowercase()?.replace("_", "")) {
      null,
      "state" -> {}
      "clear" -> clear()
      "connect" -> act("cast connect${name?.let { " " + line(it) }.orEmpty()}")
      "disconnect",
      "suspend",
      "resume",
      "play",
      "pause",
      "stop",
      "error" -> act("cast $asked")
      "adddevice" -> {
        requireNotNull(name) { "cast: `name` is required" }
        require(", " !in name && ']' !in name) { "cast: `name` has no `, ` or `]`" }
        act("cast add ${line(name)}")
      }
      "removedevice" ->
        act("cast remove ${line(requireNotNull(name) { "cast: `name` is required" })}")
      "cleardevices" -> receivers(act("cast")).forEach { act("cast remove $it") }
      "seek" -> require(place(request) != null) { "cast: `positionMs` is required" }
      "volume" -> require("volume" in request) { "cast: `volume` is required" }
      "mute" -> if ("mute" !in request) act("cast mute on")
      else -> throw IllegalArgumentException("cast: the aglose backend's `action` has no $action")
    }
    request.number("volume")?.let {
      require(it in 0.0..1.0) { "cast: `volume` is from 0 to 1" }
      act("cast volume ${Math.round(it * 100)}")
    }
    request.boolean("mute")?.let { act("cast mute ${if (it) "on" else "off"}") }
    place(request)?.let {
      require(it >= 0) { "cast: `positionMs` is 0 or more" }
      act("cast seek ${(it / 1000).toBigDecimal().toPlainString()}")
    }
    return state()
  }

  private fun place(request: JsonObject) =
    request.number("positionMs") ?: request.number("position")

  /** As the app found it: one receiver, and no session. */
  private fun clear() {
    val status = act("cast")
    if (!status.contains(" session=none")) act("cast disconnect")
    receivers(status).forEach { act("cast remove $it") }
    listOf("cast add $RECEIVER", "cast launch ok", "cast load ok").forEach(::act)
  }

  private fun state(): JsonObject {
    val status = act("cast")
    val receivers = receivers(status)
    val session = Regex("] session=(\\w+)").find(status)?.groupValues?.get(1) ?: "none"
    val on = ON.find(status)?.destructured
    return buildJsonObject {
      put(
        "castStateName",
        when {
          session == "connected" -> "CONNECTED"
          session != "none" -> "CONNECTING"
          receivers.isEmpty() -> "NO_DEVICES_AVAILABLE"
          else -> "NOT_CONNECTED"
        },
      )
      put("connected", session == "connected")
      put("suspended", session == "suspended")
      put("devices", JsonArray(receivers.map { buildJsonObject { put("friendlyName", it) } }))
      if (on == null) put("activeDevice", JsonNull)
      on?.let { (name, volume, muted) ->
        put("activeDevice", buildJsonObject { put("friendlyName", name) })
        put("volume", volume.toInt() / 100.0)
        put("mute", muted.isNotEmpty())
      }
      val media = on?.component4().orEmpty()
      val playing = MEDIA.find(media)?.destructured
      put("playerStateName", playing?.component1()?.uppercase() ?: "IDLE")
      Regex("^idle (\\w+)").find(media)?.let {
        // The receiver's word for it has two Ls, the simulator's one.
        put("idleReason", it.groupValues[1].uppercase().replace("CANCELLED", "CANCELED"))
      }
      playing?.let { (_, at, length, title, content) ->
        put("streamPositionMs", millis(at))
        if (length.isNotEmpty()) put("streamDurationMs", millis(length))
        if (title.isNotEmpty()) put("mediaTitle", title)
        if (content.isNotEmpty()) put("contentId", content)
      }
      put("status", status)
    }
  }

  private fun millis(seconds: String) = Math.round(seconds.toDouble() * 1000)

  private fun receivers(status: String): List<String> =
    status.substringAfter("receivers=[", "").substringBefore("] session=").split(", ").filter {
      it.isNotEmpty()
    }

  private fun line(value: String): String {
    require(value.isNotBlank() && value.none { it == '\n' || it == '\r' }) {
      "cast: a receiver's name is one line of text"
    }
    return value
  }

  private fun act(line: String): String = app().play(line)

  companion object {
    /** The receiver's name, as the simulator's own command takes it. */
    private val NAMES = listOf("device", "friendlyName", "name")
    val FIELDS = NAMES.toSet() + setOf("action", "positionMs", "position", "volume", "mute")

    private const val RECEIVER = "Living Room TV"
    private val ON =
      Regex(
        """ on="(.*?)" app=\S+ volume=(\d+)( muted)? media=(.*?)(?: launch=\d+)?(?: load=fail)? messages=\[""",
      )
    private val MEDIA =
      Regex(
        """^(playing|paused|buffering|loading) ([\d.]+)(?:/([\d.]+))?(?: item=\d+/\d+)?(?: "(.*)")? ?(\S*)$""",
      )
  }
}
