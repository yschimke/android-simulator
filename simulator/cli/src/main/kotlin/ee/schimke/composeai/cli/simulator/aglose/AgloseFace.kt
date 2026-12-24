package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

/**
 * `watchface` over aglose's apksim: a watch face of the app's or one in the Watch Face Format, its
 * style and its complications. With no face, a complication is asked for its data on its own, which
 * is what the simulator's demo face is for.
 */
internal class AgloseFace(
  private val app: () -> AgloseApp,
  private val pause: () -> Unit = { Thread.sleep(POLL_MS) },
) {

  fun handle(request: JsonObject): JsonObject {
    val op = request.string("op") ?: "status"
    val takes =
      OPS[op]
        ?: throw IllegalArgumentException(
          "watchface: the aglose backend's `op` is ${OPS.keys.joinToString()}, not $op",
        )
    val not = request.keys - setOf("cmd", "id", "device", "op") - takes
    require(not.isEmpty()) { "watchface: `op: $op` does not take ${not.sorted().joinToString()}" }
    when (op) {
      "set" -> show(request.needed("component", op))
      "unset" -> if (face() != null) act("watchface remove")
      "config" -> config(request)
      "complication" -> complication(request)
      "uncomplication" ->
        if (face() == null) act("complication remove")
        else act("watchface set ${request.needed("slot", op)}")
      "tap" -> return tap(request)
    }
    return status()
  }

  /** Shows a face, and fails when apksim or the face itself does. */
  fun show(component: String) {
    val file = File(component)
    if (component.endsWith(".apk", ignoreCase = true)) {
      require(file.isFile) { "watchface: no such APK: $component" }
      // apksim's own working folder is another, and its commands are words between spaces.
      require(' ' !in file.absolutePath) { "watchface: apksim takes no space in a path: $file" }
      act("watchface show ${file.absolutePath}")
    } else act("watchface show ${component.word("component")}")
    val shown = loaded("watchface")
    slotsLoaded()
    FAILED.find(shown)?.let { throw AgloseCommandFailed("watchface: ${it.groupValues[1]}") }
  }

  /** apksim answers a `show` at once, and says `loading` until the app has answered it. */
  private fun loaded(what: String): String {
    var said = act(what)
    var tries = LOAD_MS / POLL_MS
    while (LOADING.containsMatchIn(said) && tries-- > 0) {
      pause()
      said = act(what)
    }
    return said
  }

  /**
   * The sources of a face's slots have answered, or one takes so long that the face is shown
   * without.
   */
  private fun slotsLoaded() {
    var tries = SLOT_MS / POLL_MS
    while (SLOT_LOADING.containsMatchIn(bare(act("watchface"))) && tries-- > 0) pause()
  }

  private fun config(request: JsonObject) {
    val map = (request["config"] ?: request["values"]) as? JsonObject
    val chosen =
      map?.mapValues { (it.value as? JsonPrimitive)?.contentOrNull }
        ?: mapOf(request.needed("configId", "config") to request.needed("value", "config"))
    require(chosen.isNotEmpty()) { "watchface: `config` names no setting" }
    chosen.forEach { (setting, option) ->
      requireNotNull(option) { "watchface: `$setting` needs an option's id" }
      act("watchface style ${setting.word("config")}=${option.word(setting)}")
    }
  }

  private fun complication(request: JsonObject) {
    val source = request.needed("component", "complication").word("component")
    val type = request.string("type")?.let { " " + type(it) } ?: ""
    if (face() == null) {
      require("slot" !in request) { "watchface: there is no watch face with a slot" }
      act("complication show $source$type")
      loaded("complication")
    } else {
      act("watchface set ${request.needed("slot", "complication")} $source$type")
      slotsLoaded()
    }
  }

  private fun tap(request: JsonObject): JsonObject {
    val face = face()
    if (face == null) {
      act("complication tap")
      return buildJsonObject { put("tapped", true) }
    }
    require(app().info().activity?.endsWith(SCREEN) == true) {
      "watchface: another screen covers the face"
    }
    val slot = request.needed("slot", "tap")
    val bounds =
      face.slots.firstOrNull { it.id == slot }?.bounds
        ?: throw IllegalArgumentException("watchface: no slot $slot on the display")
    act("tap ${bounds.centerX.toInt()} ${bounds.centerY.toInt()}")
    return buildJsonObject {
      put("slot", slot.toInt())
      put("tapped", true)
    }
  }

  private class Slot(
    val id: String,
    val bounds: java.awt.Rectangle?,
    val types: List<String>,
    val source: String?,
  )

  private class Face(val name: String, val state: String, val slots: List<Slot>)

  /** The face in front, as `watchface` says it; null with none. */
  private fun face(): Face? {
    val said = act("watchface")
    if (said == "no watch face") return null
    // A complication's own text may look like the start of a slot.
    val starts = SLOTS.findAll(bare(said)).map { it.range }.toList()
    val parts =
      (listOf(-1) + starts.map { it.last }).zip(starts.map { it.first } + said.length) { from, to ->
        said.substring(from + 1, to)
      }
    val (name, state) = parts.first().split(' ', limit = 2)
    val slots =
      parts.drop(1).mapNotNull(SLOT::matchEntire).map { slot ->
        val (id, left, top, right, bottom, types, source) = slot.destructured
        val bounds =
          if (left.isEmpty()) null
          else
            java.awt.Rectangle(
              left.toInt(),
              top.toInt(),
              right.toInt() - left.toInt(),
              bottom.toInt() - top.toInt(),
            )
        Slot(id, bounds, types.split(','), source.ifEmpty { null })
      }
    return Face(name, state, slots)
  }

  private fun status(): JsonObject {
    val face = face()
    return buildJsonObject {
      put("watchFace", face?.name)
      if (face != null) {
        // A face in the Watch Face Format has a package and no class.
        put("kind", if ('/' in face.name) "androidx" else "dwf-runtime")
        put("rendering", face.state == "loading")
        put("error", face.state.takeIf { it.startsWith("error: ") }?.removePrefix("error: "))
        put("slots", JsonArray(face.slots.map(::slot)))
        put("configurations", if (face.state == "shown") styles() else JsonArray(emptyList()))
      }
      val filled =
        if (face != null) face.slots.mapNotNull { s -> s.source?.let { source(it, s.id) } }
        else
          listOfNotNull(
            act("complication").takeIf { it != "no complication" }?.let { source(it, null) },
          )
      put("complications", JsonArray(filled))
      put(
        "available",
        buildJsonObject {
          put("watchFaces", names(act("watchface list")))
          put("complicationSources", names(act("complication list")))
        },
      )
    }
  }

  private fun slot(slot: Slot) = buildJsonObject {
    put("id", slot.id.toInt())
    put("supportedTypes", JsonArray(slot.types.map { JsonPrimitive(TYPES[it] ?: 0) }))
    slot.bounds?.let {
      put(
        "bounds",
        buildJsonObject {
          put("left", it.x)
          put("top", it.y)
          put("right", it.x + it.width)
          put("bottom", it.y + it.height)
          put("centerX", it.centerX.toInt())
          put("centerY", it.centerY.toInt())
        },
      )
    }
  }

  /** `app/.Count SHORT_TEXT shown requests=1 answers=1 text="0" title="a" icon tap`. */
  private fun source(said: String, slot: String?): JsonObject {
    val (name, type, state) = said.split(' ', limit = 3) + listOf("", "")
    val fields =
      FIELD.findAll(state).associate { f ->
        f.groupValues[1] to f.groupValues[2].ifEmpty { f.groupValues[3] }
      }
    return buildJsonObject {
      slot?.let { put("slot", it.toInt()) }
      put("source", name)
      put("type", TYPES[type]?.let(::JsonPrimitive) ?: JsonNull)
      fields["answers"]?.let { put("updates", it.toInt()) }
      put("text", fields["text"]?.unquoted())
      fields["title"]?.let { put("title", it.unquoted()) }
      fields["value"]?.toDoubleOrNull()?.let { put("value", it) }
      put("hasTapAction", state.replace(QUOTED, "").endsWith(" tap"))
      state.takeIf { it.startsWith("error: ") }?.let { put("error", it.removePrefix("error: ")) }
    }
  }

  /** `color=red*|green hour=0..24,12`: the options with the chosen one starred, or a range. */
  private fun styles(): JsonArray {
    val said =
      try {
        act("watchface style")
      } catch (_: AgloseCommandFailed) {
        // A face of the older library, which has no styles.
        return JsonArray(emptyList())
      }
    return JsonArray(
      STYLE.findAll(said)
        .map {
          val (id, options) = it.destructured
          buildJsonObject {
            put("id", id)
            val range = RANGE.matchEntire(options)?.destructured
            if (range != null) {
              val (min, max, value) = range
              put("value", value)
              put("min", min)
              put("max", max)
            } else {
              val all = options.split('|')
              put("value", all.firstOrNull { o -> o.endsWith("*") }?.removeSuffix("*"))
              val ids = all.map { o -> buildJsonObject { put("id", o.removeSuffix("*")) } }
              put("options", JsonArray(ids))
            }
          }
        }
        .toList(),
    )
  }

  private fun names(list: String) =
    JsonArray(NAMED.findAll(list).map { JsonPrimitive(it.groupValues[1]) }.toList())

  private fun type(asked: String): String {
    val name = asked.uppercase()
    return ALIASES[name]
      ?: name.takeIf { it in TYPES }
      ?: TYPES.entries.firstOrNull { "${it.value}" == asked }?.key
      ?: throw IllegalArgumentException("watchface: no complication type $asked")
  }

  private fun JsonObject.needed(field: String, op: String): String =
    requireNotNull(string(field)?.ifEmpty { null }) { "watchface: `op: $op` needs `$field`" }

  private fun String.word(field: String): String = also {
    require(it.isNotEmpty() && it.none(Char::isWhitespace)) { "watchface: no spaces in `$field`" }
  }

  private fun String.unquoted() =
    replace(ESCAPED) { if (it.groupValues[1] == "n") "\n" else it.groupValues[1] }

  /** What apksim [said] with the texts in it blanked, each as long as it was. */
  private fun bare(said: String) = said.replace(QUOTED) { "_".repeat(it.value.length) }

  private fun act(line: String): String = app().command(line)

  companion object {
    /** The fields each `op` takes. */
    private val OPS =
      mapOf(
        "status" to emptySet(),
        "set" to setOf("component"),
        "unset" to emptySet(),
        "config" to setOf("config", "values", "configId", "value"),
        "complication" to setOf("component", "slot", "type"),
        "uncomplication" to setOf("slot"),
        "tap" to setOf("slot"),
      )

    val FIELDS: Map<String, Set<String>> = mapOf("watchface" to OPS.values.flatten().toSet() + "op")

    /** The library's numbers, by apksim's names, which are those of the manifest. */
    private val TYPES =
      mapOf(
        "SHORT_TEXT" to 3,
        "LONG_TEXT" to 4,
        "RANGED_VALUE" to 5,
        "ICON" to 6,
        "SMALL_IMAGE" to 7,
        "LARGE_IMAGE" to 8,
        "GOAL_PROGRESS" to 13,
        "WEIGHTED_ELEMENTS" to 14,
      )

    /** The library's names where the manifest has others. */
    private val ALIASES = mapOf("MONOCHROMATIC_IMAGE" to "ICON", "PHOTO_IMAGE" to "LARGE_IMAGE")

    private val SLOTS = Regex("""; slot (?=-?\d+ (?:off|\[))""")
    private val SLOT =
      Regex(
        """(-?\d+) (?:off|\[(-?\d+),(-?\d+)]\[(-?\d+),(-?\d+)]) ([A-Z_,]*)(?:: (.*))?""",
        RegexOption.DOT_MATCHES_ALL,
      )
    private val QUOTED = Regex(""""(?:[^"\\]|\\.)*"""")
    private val FIELD = Regex("""(\w+)=(?:"((?:[^"\\]|\\.)*)"|(\S+))""")
    private val STYLE = Regex("""(\S+?)=(.*?)(?= \S+?=|$)""")
    private val RANGE = Regex("""(.+)\.\.(.+),(.+)""")
    private val NAMED = Regex("""([\w.]+/[\w.$]+) """")
    private val LOADING = Regex("""^(no watch face|\S+( [A-Z_]+)? loading.*)$""")
    private val FAILED = Regex("""^\S+ error: (.*)$""")
    private val SLOT_LOADING = Regex(""": \S+ [A-Z_]+ loading""")
    private val ESCAPED = Regex("""\\(.)""")

    /** apksim's screen that a face is on. */
    private const val SCREEN = "WearWatchFaces\$FaceActivity"
    private const val SLOT_MS = 5_000L
    private const val POLL_MS = 100L
    private const val LOAD_MS = 25_000L
  }
}
