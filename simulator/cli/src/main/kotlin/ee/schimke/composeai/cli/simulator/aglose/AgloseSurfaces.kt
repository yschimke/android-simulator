package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.nio.file.Files
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * What an app shows outside its own window: its widgets on a home screen, a headset's room and the
 * display of AI glasses. apksim answers each with one line of JSON (`widget info`, `xr info`,
 * `glasses info`), given here by the simulator's names.
 */
internal class AgloseSurfaces(private val app: () -> AgloseApp) {

  fun handle(cmd: String, request: JsonObject): JsonObject =
    when (cmd) {
      "widgets" -> read("widget info")
      "widget" -> widget(request)
      "xr" -> xr(request)
      "glasses" -> glasses(request)
      "touchpad" -> touchpad(request)
      else -> error("unreachable: $cmd")
    }

  // Widgets

  private fun widget(request: JsonObject): JsonObject {
    fun id() = requireNotNull(request.int("widgetId")) { "widget: name the widget with `widgetId`" }
    fun pair(x: String, y: String, between: String): String? {
      val (first, second) = request.int(x) to request.int(y)
      require((first == null) == (second == null)) { "widget: `$x` and `$y` go together" }
      return first?.let { "$it$between$second" }
    }
    when (val action = request.string("action")) {
      "add" -> {
        val at = listOfNotNull(pair("spanX", "spanY", "x"), pair("cellX", "cellY", ","))
        act("widget add ${(listOf(provider(request.required("provider"))) + at).joinToString(" ")}")
      }
      "remove" -> act("widget remove ${id()}")
      "resize" ->
        act(
          "widget resize ${id()} " +
            requireNotNull(pair("spanX", "spanY", "x")) {
              "widget: `spanX` and `spanY` are required"
            },
        )
      "update" -> act("widget update" + (request.int("widgetId")?.let { " $it" } ?: ""))
      "reconfigure" -> act("widget configure ${id()}")
      "pin" ->
        when (val answer = request.string("answer")) {
          "accept",
          "reject" -> act("widget pin $answer")
          else ->
            throw IllegalArgumentException("widget: `answer` is accept or reject, not $answer")
        }
      else ->
        throw IllegalArgumentException(
          "widget: `action` is add, remove, resize, update, reconfigure or pin, not $action",
        )
    }
    return read("widget info")
  }

  /** A provider by its class, the end of its class or its label, as the simulator takes it. */
  private fun provider(named: String): String {
    val all = read("widget info").getValue("providers").jsonArray.map { it.jsonObject }
    val cls = named.substringAfter('/')
    val found =
      all.firstOrNull { it.string("label") == named }
        ?: all.firstOrNull {
          val name = it.required("provider")
          name == cls || name.endsWith(if (cls.startsWith(".")) cls else ".$cls")
        }
    return found?.string("provider")
      ?: throw IllegalArgumentException(
        "widget: no provider $named; the app has ${all.map { it.string("provider") }}",
      )
  }

  // A headset

  private fun xr(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null -> {}
      "reset" -> act("xr reset")
      "enter_full_space" -> act("xr space full")
      "enter_home_space" -> act("xr space home")
      "clear_anchors" -> act("xr anchors clear")
      else ->
        throw IllegalArgumentException(
          "xr: `action` is reset, enter_full_space, enter_home_space or clear_anchors, not $action",
        )
    }
    val space =
      request.string("space")
        ?: request.boolean("fullSpace")?.let { full -> if (full) "full" else "home" }
    space?.let { act("xr space $it") }
    // apksim sets the whole view, and the whole head, at once.
    val view = listOf("yaw", "pitch", "distance")
    if (view.any { it in request }) {
      val now = read("xr info")
      act("xr view " + view.joinToString(" ") { "${request.number(it) ?: now.number(it)}" })
    }
    request.string("focus")?.let { act("xr focus ${it.trim().ifEmpty { "none" }}") }
    request.boolean("roomGuides")?.let { act("xr guides ${onOff(it)}") }
    request.number("passthroughOpacity")?.let { act("xr passthrough $it") }
    (request["head"] as? JsonObject)?.let { head ->
      val now = read("xr info").getValue("head").jsonArray.map { it.jsonPrimitive.content }
      act(
        "xr head " +
          HEAD.withIndex().joinToString(" ") { (i, key) -> head.number(key)?.toString() ?: now[i] },
      )
    }
    return described(read("xr info"))
  }

  private fun described(xr: JsonObject): JsonObject = buildJsonObject {
    val panels = xr.getValue("panels").jsonArray.map { it.jsonObject }
    put("space", xr["space"] ?: JsonNull)
    put("fullSpace", xr.string("space") == "full")
    put("sessionActive", xr["scene"] ?: JsonNull)
    for (same in listOf("yaw", "pitch", "distance")) put(same, xr[same] ?: JsonNull)
    put("focus", xr.string("focus") ?: "none")
    put("roomGuides", xr["guides"] ?: JsonNull)
    put("passthroughOpacity", xr["passthrough"] ?: JsonNull)
    put("head", JsonObject(HEAD.zip(xr.getValue("head").jsonArray).toMap()))
    // Those in the room: apksim lists no hidden one.
    put("visiblePanels", panels.size)
    put(
      "panels",
      JsonArray(
        panels.map { panel ->
          buildJsonObject {
            put("name", panel["name"] ?: JsonNull)
            put("main", panel.string("name") == "main")
            put("widthPx", panel["width"] ?: JsonNull)
            put("heightPx", panel["height"] ?: JsonNull)
            fields(panel["metres"], "widthMeters", "heightMeters")
            fields(panel["position"], "x", "y", "z")
            // Around the panel as it is seen, in the screen's pixels.
            put("bounds", panel["bounds"] ?: JsonNull)
          }
        },
      ),
    )
    for (same in listOf("planes", "anchors", "persistedAnchors")) put(same, xr[same] ?: JsonNull)
  }

  private fun kotlinx.serialization.json.JsonObjectBuilder.fields(
    array: JsonElement?,
    vararg names: String,
  ) = names.zip(array?.jsonArray.orEmpty()).forEach { (name, value) -> put(name, value) }

  // AI glasses

  private fun glasses(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null,
      "",
      "describe" -> {}
      "camera" -> act("glasses camera")
      else -> throw IllegalArgumentException("glasses: `action` is camera, not $action")
    }
    if ("batteryLevel" in request || "charging" in request) {
      val now = read("glasses info")
      val level = request.int("batteryLevel") ?: now.int("battery")
      val charging = request.boolean("charging") ?: now.boolean("charging")
      act("glasses battery $level" + if (charging == true) " charging" else "")
    }
    request.boolean("active")?.let { act("glasses active ${onOff(it)}") }
    request.boolean("visualsOn")?.let { act("glasses visuals ${onOff(it)}") }
    request.boolean("audioOn")?.let { act("glasses audio ${onOff(it)}") }
    val glasses = read("glasses info")
    return JsonObject(glasses.mapKeys { (key, _) -> GLASSES[key] ?: key })
  }

  private fun touchpad(request: JsonObject): JsonObject {
    val gesture = request.required("gesture")
    when (gesture) {
      "tap" -> act("glasses tap")
      "swipe_forward",
      "swipe_backward",
      "swipe_up",
      "swipe_down" -> act("glasses swipe ${gesture.removePrefix("swipe_")}")
      else ->
        throw IllegalArgumentException(
          "touchpad: `gesture` is tap, swipe_forward, swipe_backward, swipe_up or swipe_down, not $gesture",
        )
    }
    return buildJsonObject {
      put("gesture", gesture)
      put("display", read("glasses info")["display"] ?: JsonNull)
    }
  }

  /** The PNG of [display], which is the connected glasses', or null: it is the app's own. */
  fun screenshot(display: Int): ByteArray? {
    if (display == 0) return null
    val glasses =
      try {
        read("glasses info").int("display")
      } catch (_: AgloseCommandFailed) {
        null
      }
    require(display == glasses) {
      "screenshot: there is no display $display" +
        (glasses?.let { " (0, and the glasses' $it)" } ?: "")
    }
    val file: File = Files.createTempFile("aglose-glasses", ".png").toFile()
    try {
      act("glasses shot $file")
      return file.readBytes()
    } finally {
      file.delete()
    }
  }

  private fun onOff(on: Boolean) = if (on) "on" else "off"

  private fun read(line: String): JsonObject = Json.parseToJsonElement(act(line)).jsonObject

  private fun act(line: String): String = app().command(line)

  companion object {
    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "widgets" to emptySet(),
        "widget" to
          setOf("action", "provider", "widgetId", "cellX", "cellY", "spanX", "spanY", "answer"),
        "xr" to
          setOf("action", "space", "fullSpace", "yaw", "pitch", "distance", "focus") +
            setOf("roomGuides", "passthroughOpacity", "head"),
        "glasses" to setOf("action", "batteryLevel", "charging", "active", "visualsOn", "audioOn"),
        "touchpad" to setOf("gesture"),
      )

    private val HEAD = listOf("x", "y", "z", "yaw", "pitch")

    /** apksim's names of the glasses' state, where the simulator has others. */
    private val GLASSES =
      mapOf(
        "device" to "deviceName",
        "battery" to "batteryLevel",
        "visuals" to "visualsOn",
        "audio" to "audioOn",
      )
  }
}
