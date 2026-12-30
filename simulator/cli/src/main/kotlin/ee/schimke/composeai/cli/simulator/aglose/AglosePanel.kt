package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec
import ee.schimke.composeai.simulator.plugin.ControlSpec
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/** A control panel as it is now: what it offers, what its controls say and what sets them. */
internal class AglosePanel(
  private val spec: ControlPanelSpec,
  /** Whether the app uses what the panel is for: a host then opens it by itself. */
  private val active: Boolean,
  private val values: Map<String, Any?>,
  /** Makes a change, whose values are each within their control's range. */
  private val change: (JsonObject) -> Unit,
) {
  val id: String = spec.id
  val order: Int = spec.order

  /** As the simulator's own `controls` describes one; its host writes the document itself. */
  fun describe(): JsonObject = buildJsonObject {
    put("id", spec.id)
    put("title", spec.title)
    put("order", spec.order)
    put("active", active)
    put("featured", spec.featured)
    put("document", false)
    put(
      "controls",
      JsonArray(spec.controls.map { Json.parseToJsonElement(it.toJson().toString()) }),
    )
    // One without a value says so: a host keeps what it shows of one that is left out.
    val shown = spec.controls.filter { it.type() != ControlSpec.Type.ACTION }.map { it.key() }
    put("values", JsonObject(shown.associateWith { json(values[it]) }))
  }

  fun set(asked: JsonObject) {
    require(asked.isNotEmpty()) { "controls: `set` needs a value" }
    change(
      JsonObject(
        asked.mapValues { (key, value) ->
          val control =
            requireNotNull(spec.control(key)) { "controls: the panel $id has no control $key" }
          json(control.coerce(plain(value)))
        },
      ),
    )
  }

  companion object {
    /**
     * [spec] without the controls that this backend has nothing for, and with [instead] of some.
     */
    fun only(
      spec: ControlPanelSpec,
      vararg keys: String,
      instead: List<ControlSpec> = emptyList(),
    ): ControlPanelSpec {
      val controls =
        spec.controls
          .filter { it.key() in keys }
          .map { control -> instead.firstOrNull { it.key() == control.key() } ?: control }
      return ControlPanelSpec(spec.id, spec.title, spec.order, controls, spec.featured)
    }

    /** The action that [values] press, or null when they are other controls'. */
    fun ControlPanelSpec.pressed(values: JsonObject): String? =
      values.keys.firstOrNull { control(it)?.type() == ControlSpec.Type.ACTION }

    /** What [described] says of the controls that are read back under their own names. */
    fun ControlPanelSpec.read(described: JsonObject): Map<String, Any?> =
      controls
        .filter { it.type() != ControlSpec.Type.ACTION }
        .mapNotNull { control ->
          (described[control.key()] as? JsonPrimitive)?.let { control.key() to it }
        }
        .toMap()

    const val MAX_LINE = 80

    fun clip(line: String): String =
      if (line.length <= MAX_LINE) line else line.take(MAX_LINE - 3) + "..."

    private fun json(value: Any?): JsonElement =
      when (value) {
        null -> JsonNull
        is JsonElement -> value
        is Boolean -> JsonPrimitive(value)
        is Number -> JsonPrimitive(value)
        else -> JsonPrimitive("$value")
      }

    /** As [ControlSpec.coerce] takes it. */
    private fun plain(value: JsonElement): Any? {
      val one = value as? JsonPrimitive ?: return value
      if (one.isString) return one.content
      return one.content.toBooleanStrictOrNull() ?: one.content.toDoubleOrNull()
    }
  }
}
