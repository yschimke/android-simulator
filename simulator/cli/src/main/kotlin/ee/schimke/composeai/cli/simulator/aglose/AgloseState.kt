package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.StateFiles
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/**
 * A device's preconfigured state: `--state`'s documents and the `configure` command's. Each section
 * is a command of the control channel and its entries that command's arguments, so what the bridge
 * answers is what can be preset.
 */
internal class AgloseState(private val request: (JsonObject) -> JsonObject) {

  fun handle(request: JsonObject): JsonObject {
    val state =
      requireNotNull(request["state"] as? JsonObject) { "configure: `state` is a document" }
    val sections = of(state)
    val (known, others) = sections.partition { AgloseBridge.takes(it.command) }
    apply(known)
    return buildJsonObject {
      put("applied", JsonArray(known.map { JsonPrimitive(it.command) }.distinct()))
      put("skipped", JsonArray(others.map { JsonPrimitive(it.command) }.distinct()))
    }
  }

  fun apply(sections: List<Entry>) {
    for ((command, arguments) in sections) {
      try {
        request(JsonObject(arguments + ("cmd" to JsonPrimitive(command))))
      } catch (e: Exception) {
        throw IllegalStateException("state section `$command`: ${e.message}", e)
      }
    }
  }

  /** One entry of a section: a command and its arguments. */
  data class Entry(val command: String, val arguments: JsonObject)

  companion object {
    val FIELDS: Map<String, Set<String>> = mapOf("configure" to setOf("state"))
    const val FLAG = "--state"

    /** The name that a document's `devices` may have sections under. */
    const val DEVICE = "--state-device"
    private const val CLOCK = "clock"
    private val METADATA = setOf("schema", "name", "description")

    /** The sections of the [files] for [device], in order; a repeated one's entries follow on. */
    fun read(files: List<File>, device: String): List<Entry> =
      StateFiles.forDevice(StateFiles.merge(files), device)
        ?.let { of(Json.parseToJsonElement(it).jsonObject) }
        .orEmpty()

    /** The clock, which apksim takes as it starts, and the rest. */
    fun clock(entries: List<Entry>): Pair<JsonObject?, List<Entry>> {
      val (clocks, rest) = entries.partition { it.command == CLOCK }
      // The last file has the last word, as in the simulator.
      val clock = clocks.fold(emptyMap<String, JsonElement>()) { all, it -> all + it.arguments }
      return (if (clocks.isEmpty()) null else JsonObject(clock)) to rest
    }

    /** The launch options that a [clock] comes to. */
    fun options(clock: JsonObject): List<String> {
      (clock.keys - setOf("time", "timeZone", "frozen")).firstOrNull()?.let {
        throw IllegalArgumentException("apksim takes no `$it` in a --state file's `clock`")
      }
      val zone = clock.string("timeZone")
      val time = clock.string("time")?.let { AgloseClock.parse(it, zone).toString() }
      val frozen = clock.boolean("frozen") == true
      require(time != null || !frozen) { "a stopped `clock` needs a `time` on apksim" }
      val stopped = if (frozen) AgloseClock.FROZEN else ""
      return listOfNotNull(time).flatMap { listOf(AgloseBridge.CLOCK, it + stopped) } +
        listOfNotNull(zone).flatMap { listOf(AgloseBridge.TIME_ZONE, it) }
    }

    private fun of(state: JsonObject): List<Entry> {
      for (key in listOf("include", "devices", "launch", "services")) {
        require(key !in state) { "configure takes no `$key`: the launcher resolves it" }
      }
      return (state - METADATA).flatMap { (command, value) ->
        val entries = value as? JsonArray ?: JsonArray(listOf(value))
        entries.jsonArray.map {
          Entry(
            command,
            requireNotNull(it as? JsonObject) {
              "section `$command` is an object or a list of them"
            },
          )
        }
      }
    }
  }
}
