package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.aglose.AglosePanel.Companion.only
import ee.schimke.composeai.cli.simulator.aglose.AglosePanel.Companion.pressed
import ee.schimke.composeai.cli.simulator.aglose.AglosePanel.Companion.read
import ee.schimke.composeai.simulator.BuiltInControlPanels
import ee.schimke.composeai.simulator.SimulatorLocations
import ee.schimke.composeai.simulator.car.CarControlsSpec
import ee.schimke.composeai.simulator.glasses.GlassesControlsSpec
import ee.schimke.composeai.simulator.plugin.ControlSpec
import ee.schimke.composeai.simulator.xr.XrControlsSpec
import java.util.Locale
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The control panels (`controls`) that sim.coo.ee and the desktop draw beside the device. apksim
 * has none: each is the simulator's own description of the panel, less the controls that apksim has
 * nothing for, over the commands that this bridge answers anyway ([run]).
 *
 * apksim does not say when a value changes, so once a client has asked for the panels they are read
 * every [EVERY_MS] and a `controls` event has each that differs from the last one sent.
 */
internal class AgloseControls(
  private val device: Device,
  playServices: Boolean,
  /** Answers one of this bridge's own commands. */
  private val run: (JsonObject) -> JsonObject,
  private val event: (JsonObject) -> Unit,
  private val app: () -> AgloseApp,
) {
  /** What decides which panels there are. */
  data class Device(val watch: Boolean = false, val tv: Boolean = false, val car: Boolean = false)

  private val google = if (playServices) AgloseGooglePanels(run, app) else null
  private val widgets = AgloseWidgetPanel(run)

  /** The devices that this one turned out not to be, or to have: they are not asked again. */
  private val absent = mutableSetOf<String>()
  private val lastKey = mutableMapOf<String, String>()

  /** What a client was last told of each panel, by its id, once one has asked. */
  private var told: MutableMap<String, JsonObject>? = null

  /** An app has started: its device may have other panels, and none of them was used. */
  fun started() {
    absent.clear()
    lastKey.clear()
    google?.started()
    widgets.started()
  }

  fun watching(): Boolean = told != null

  fun look() {
    val told = told ?: return
    google?.refresh()
    for (panel in panels()) {
      val now = panel.describe()
      if (told.put(panel.id, now) != now) {
        event(
          buildJsonObject {
            put("event", COMMAND)
            put("panel", now)
          },
        )
      }
    }
  }

  fun handle(request: JsonObject): JsonObject {
    google?.refresh()
    return when (val op = request.string("op") ?: "list") {
      "list" -> {
        val now = panels().map { it.id to it.describe() }
        // What was not in the last event is news to the other clients, whoever asked for this list.
        if (told == null) told = now.toMap(mutableMapOf())
        buildJsonObject { put("panels", JsonArray(now.map { it.second })) }
      }
      "document" ->
        buildJsonObject {
          put("panel", panel(request).id)
          // The host's own, from the panel's controls.
          put("document", JsonNull)
        }
      "set" -> {
        panel(request)
          .set(
            request["values"] as? JsonObject
              ?: JsonObject(
                mapOf(
                  request.required("key") to
                    requireNotNull(request["value"]) { "controls: `value` is required" },
                ),
              ),
          )
        google?.refresh()
        buildJsonObject { put("panel", panel(request).describe()) }
      }
      else -> throw IllegalArgumentException("controls: `op` is list, set or document, not $op")
    }
  }

  private fun panel(request: JsonObject): AglosePanel {
    val id = request.required("panel")
    return requireNotNull(panels().firstOrNull { it.id == id }) { "controls: no panel $id" }
  }

  private fun panels(): List<AglosePanel> =
    (listOfNotNull(
        if (device.tv) television() else null,
        there("location", ::location),
        if (device.car) car() else null,
        there("glasses", ::glasses),
        there("xr", ::xr),
        if (device.watch) there("whs", ::health) else null,
        there("widgets", widgets::panel),
      ) + google?.panels().orEmpty())
      .sortedWith(compareBy({ it.order }, { it.id }))

  /** What [read] has, or null for good when this device has no such thing. */
  private fun there(id: String, read: () -> AglosePanel?): AglosePanel? {
    if (id in absent) return null
    val panel =
      try {
        read()
      } catch (_: AgloseCommandFailed) {
        null
      }
    if (panel == null) absent += id
    return panel
  }

  private fun ask(command: String, vararg fields: Pair<String, Any?>): JsonObject =
    run(
      buildJsonObject {
        put("cmd", command)
        for ((name, value) in fields) {
          when (value) {
            is JsonPrimitive -> put(name, value)
            is Number -> put(name, value)
            else -> put(name, "$value")
          }
        }
      },
    )

  private fun send(command: String, fields: JsonObject) =
    run(JsonObject(mapOf("cmd" to JsonPrimitive(command)) + fields))

  private fun location(): AglosePanel {
    val fix = ask("location")
    val lat = fix.number("lat")
    val lng = fix.number("lng")
    val place = if (lat == null || lng == null) null else SimulatorLocations.presetNameFor(lat, lng)
    return AglosePanel(
      LOCATION,
      active = google?.locates() ?: false,
      LOCATION.read(fix) + ("place" to place),
    ) { values ->
      // A place alone moves there; a coordinate leaves the other as it is.
      val chosen =
        values.string("place")?.let(SimulatorLocations::findByName)?.takeIf {
          "lat" !in values && "lng" !in values
        }
      if (chosen == null && "lat" !in values && "lng" !in values) return@AglosePanel
      ask(
        "location",
        "lat" to (chosen?.lat ?: values.number("lat") ?: lat ?: 0.0),
        "lng" to (chosen?.lng ?: values.number("lng") ?: lng ?: 0.0),
      )
    }
  }

  private fun health(): AglosePanel {
    val now = ask("health")
    val exercise = ask("whs")["exercise"]?.jsonObject ?: JsonObject(emptyMap())
    val state = exercise.string("state") ?: "UNKNOWN"
    val on = state != "UNKNOWN"
    fun number(key: String) = exercise.number(key) ?: 0.0
    val lines =
      mapOf(
        "exercise" to
          if (on) "${words(state)} · ${words(exercise.string("exerciseType").orEmpty())}"
          else "No exercise",
        "laps" to if (on) "${number("lapCount").toInt()}" else "—",
        "activeTime" to
          if (on) duration(exercise["activeDurationMs"]?.jsonPrimitive?.longOrNull ?: 0) else "—",
        "exerciseTotals" to
          if (on)
            "%.2f km · %d steps · %d kcal"
              .format(
                Locale.ROOT,
                number("distanceMeters") / 1_000,
                number("steps").toLong(),
                Math.round(number("calories")),
              )
          else "—",
      )
    return AglosePanel(HEALTH, active = on, HEALTH.read(now) + lines) { values ->
      val readings = values.filterKeys { it !in EXERCISE }
      if (readings.isNotEmpty()) send("health", JsonObject(readings))
      values.keys.mapNotNull(EXERCISE::get).forEach { ask("whs", *it.toTypedArray()) }
    }
  }

  private fun television(): AglosePanel = keys(BuiltInControlPanels.TV_REMOTE) { it }

  private fun car(): AglosePanel = keys(CAR, CAR_KEYS::getValue)

  /** A panel of buttons, each of which presses the key that [key] has for it. */
  private fun keys(
    spec: ee.schimke.composeai.simulator.plugin.ControlPanelSpec,
    key: (String) -> String,
  ) =
    AglosePanel(
      spec,
      active = true,
      mapOf("lastKey" to (lastKey[spec.id] ?: "none yet")),
    ) { values ->
      val button = spec.pressed(values) ?: return@AglosePanel
      val pressed = key(button)
      if (pressed.startsWith("shift ")) {
        send(
          "key",
          buildJsonObject {
            put("key", pressed.removePrefix("shift "))
            put("meta", JsonArray(listOf(JsonPrimitive("shift"))))
          },
        )
      } else ask("key", "key" to pressed)
      lastKey[spec.id] = spec.control(button).label()
    }

  private fun glasses(): AglosePanel {
    val now = ask("glasses")
    val display = now.int("display") ?: 0
    val spec = GlassesControlsSpec.SPEC
    return AglosePanel(
      GLASSES,
      active = true,
      GLASSES.read(now) +
        mapOf(
          "display" to if (display > 0) "display $display" else "the glasses' own (display 0)",
          "lastInput" to (lastKey[spec.id] ?: "none yet"),
        ),
    ) { values ->
      val action = spec.pressed(values)
      when {
        action == null -> send("glasses", values)
        action == "camera" -> ask("glasses", "action" to action)
        action.startsWith("dpad_") && display > 0 ->
          app().command("glasses key ${action.removePrefix("dpad_")}")
        action == "back" && display > 0 -> app().command("glasses back")
        action.startsWith("dpad_") || action == "back" ->
          ask("key", "key" to action.uppercase(Locale.ROOT))
        else -> ask("touchpad", "gesture" to action)
      }
      if (action != null) lastKey[spec.id] = action
    }
  }

  private fun xr(): AglosePanel {
    val now = ask("xr")
    val spec = XrControlsSpec.SPEC
    fun count(key: String) = now.int(key) ?: 0
    val focus = now.string("focus") ?: "none"
    val visible = count("visiblePanels")
    return AglosePanel(
      spec,
      active = true,
      spec.read(now) +
        mapOf(
          "session" to
            when {
              now.boolean("sessionActive") != true -> "No XR session yet"
              now.string("space") == "full" -> "Full Space active"
              else -> "Home Space active"
            },
          "panels" to
            "$visible visible panel${if (visible == 1) "" else "s"}" +
              if (focus == "none") "" else " (focus: $focus)",
          "perception" to
            "${count("planes")} planes, ${count("anchors")} anchors " +
              "(${count("persistedAnchors")} persisted)",
        ),
    ) { values ->
      val action = spec.pressed(values)
      if (action != null) ask("xr", "action" to action) else send("xr", values)
    }
  }

  companion object {
    private const val COMMAND = "controls"
    val FIELDS = mapOf(COMMAND to setOf("op", "panel", "key", "value", "values"))
    const val EVERY_MS = 1_000L

    /** apksim's fix has a place on the ground and nothing else. */
    private val LOCATION = only(BuiltInControlPanels.LOCATION, "place", "lat", "lng")

    private val HEALTH =
      only(
        BuiltInControlPanels.HEALTH_SERVICES,
        "heartRate",
        "steps",
        "exercise",
        "laps",
        "activeTime",
        "exerciseTotals",
        "pause",
        "resume",
        "end",
        instead = listOf(ControlSpec.action("end", "End (permission lost)").inGroup("Exercise")),
      )

    /**
     * The exercise's buttons, as `whs` has them. Only the app itself ends one as its user in
     * apksim, so the panel's end is one of Health Services' own.
     */
    private val EXERCISE =
      mapOf(
        "pause" to listOf("op" to "autoPause"),
        "resume" to listOf("op" to "autoResume"),
        "end" to listOf("op" to "endExercise", "reason" to "AUTO_END_PERMISSION_LOST"),
      )

    private val CAR_KEYS =
      mapOf(
        "nudgeUp" to "DPAD_UP",
        "nudgeDown" to "DPAD_DOWN",
        "nudgeLeft" to "DPAD_LEFT",
        "nudgeRight" to "DPAD_RIGHT",
        "select" to "DPAD_CENTER",
        "rotateRight" to "TAB",
        "rotateLeft" to "shift TAB",
        "back" to "BACK",
      )
    private val CAR = only(CarControlsSpec.SPEC, *CAR_KEYS.keys.toTypedArray(), "lastKey")

    /** apksim does not say which of the glasses' services the app listens to. */
    private val GLASSES =
      GlassesControlsSpec.SPEC.run {
        only(this, *(controls.map { it.key() } - "app").toTypedArray())
      }

    /** `USER_PAUSED` as `User paused`. */
    private fun words(name: String) =
      name.replace('_', ' ').lowercase(Locale.ROOT).replaceFirstChar { it.titlecase(Locale.ROOT) }

    private fun duration(millis: Long): String {
      val seconds = millis / 1_000
      val (h, m, s) = Triple(seconds / 3_600, seconds / 60 % 60, seconds % 60)
      return if (h > 0) "%d:%02d:%02d".format(Locale.ROOT, h, m, s)
      else "%d:%02d".format(Locale.ROOT, m, s)
    }
  }
}
