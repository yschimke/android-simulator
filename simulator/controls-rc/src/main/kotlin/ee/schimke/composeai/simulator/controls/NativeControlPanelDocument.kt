@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.simulator.controls

import androidx.compose.runtime.Composable
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxWidth
import ee.schimke.composeai.rccreation.compose.modifier.height
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rcplayer.protocol.RcDocumentCodec
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.log10
import kotlin.math.pow
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull

/**
 * Control panels that are whole Remote Compose documents, drawn by the document itself.
 *
 * A plugin's panel is its own document: header, layout and controls, written with the components in
 * [PanelControls] (or any Remote Compose) and played as is by every host. The panel's controls (its
 * `ControlSpec`s) stay the contract between document, host and plugin: the keys, their types and
 * ranges, and the checks `setValues` relies on. [capture] writes a default document from them, for
 * a plugin that doesn't write its own.
 *
 * The contract a document keeps, which [namedValues] and [editOf] implement for hosts:
 * - **In:** the host sets a named value per control from the panel's `values`: a float per number,
 *   a boolean per toggle, text per choice, status and text, and the chosen option's index as the
 *   integer `<key>#index` per choice ([PanelControls.choiceIndex]). [ACTIVE] is whether the app is
 *   using the panel's service, and [TITLE] the panel's title.
 * - **Out:** a document reports an edit as a host action named for the control's key, carrying the
 *   new value (a float for a number, 1 or 0 for a toggle, the option's text for a choice, the text
 *   for text), and an action as a host action with no value. The host sends it as `controls set`.
 *
 * The document holds no state of its own: a control shows the named value, the host applies an
 * edit, the simulator reports the panel's values again, and the control follows.
 */
object NativeControlPanelDocument {
  /** The named boolean a host sets: whether the app is using the panel's service now. */
  const val ACTIVE = "panel.active"

  /** The named text a host sets: the panel's title. */
  const val TITLE = "panel.title"

  /** The largest integer a float holds exactly, with every integer below it. */
  private const val EXACT_FLOAT = 16_777_216.0

  /** A control of the panel's spec, as a document draws and a host maps it. */
  sealed interface Control {
    val key: String
    val label: String

    data class Number(
      override val key: String,
      override val label: String,
      val min: Double,
      val max: Double,
      val step: Double,
      val unit: String?,
      val integer: Boolean,
    ) : Control {
      /**
       * Whether its values are beyond what a float holds exactly (±2^24): such a number is typed
       * in, and its named value is text, so a step of 1 is never lost.
       */
      val exact: Boolean
        get() = integer && maxOf(abs(min), abs(max)) > EXACT_FLOAT
    }

    data class Toggle(override val key: String, override val label: String) : Control

    data class Choice(
      override val key: String,
      override val label: String,
      val options: List<String>,
    ) : Control

    data class Action(override val key: String, override val label: String) : Control

    data class Status(override val key: String, override val label: String) : Control

    data class Text(override val key: String, override val label: String, val maxLength: Int?) :
      Control
  }

  /** The panel's controls (a `controls` panel's JSON), in order. Unknown types are left out. */
  fun controls(panel: JsonObject): List<Control> =
    (panel["controls"] as? JsonArray).orEmpty().mapNotNull { element ->
      val c = element as? JsonObject ?: return@mapNotNull null
      val key = c.string("key") ?: return@mapNotNull null
      val label = c.string("label") ?: key
      when (val type = c.string("type")) {
        "integer",
        "number" ->
          Control.Number(
            key,
            label,
            c.double("min") ?: 0.0,
            c.double("max") ?: 100.0,
            c.double("step") ?: if (type == "integer") 1.0 else 0.1,
            c.string("unit"),
            type == "integer",
          )
        "toggle" -> Control.Toggle(key, label)
        "choice" ->
          Control.Choice(
            key,
            label,
            (c["options"] as? JsonArray).orEmpty().mapNotNull {
              (it as? JsonPrimitive)?.contentOrNull
            },
          )
        "action" -> Control.Action(key, label)
        "status" -> Control.Status(key, label)
        "text" -> Control.Text(key, label, c.double("maxLength")?.toInt()?.takeIf { it > 0 })
        else -> null
      }
    }

  /**
   * The named values a host sets from a panel (its `title`, `active` and `values`): see the
   * contract above. A value a control can't take is left out, and an explicit null clears it.
   */
  fun namedValues(controls: List<Control>, panel: JsonObject): Map<String, Any> = buildMap {
    panel.string("title")?.let { put(TITLE, it) }
    (panel["active"] as? JsonPrimitive)?.booleanOrNull?.let { put(ACTIVE, it) }
    val values = panel["values"] as? JsonObject ?: return@buildMap
    for (control in controls) {
      val v = values[control.key] ?: continue
      if (v is JsonNull) {
        when (control) {
          is Control.Number -> put(control.key, if (control.exact) "" else 0f)
          is Control.Toggle -> put(control.key, false)
          is Control.Action -> {}
          // A cleared choice has no option chosen: no chip stays filled.
          is Control.Choice -> {
            put(control.key, "")
            put(PanelControls.choiceIndex(control.key), -1)
          }
          else -> put(control.key, "")
        }
        continue
      }
      val p = v as? JsonPrimitive ?: continue
      when (control) {
        is Control.Number ->
          if (control.exact)
            p.content.toBigDecimalOrNull()?.let { put(control.key, it.toPlainString()) }
          else p.doubleOrNull?.let { put(control.key, it.toFloat()) }
        is Control.Toggle -> p.booleanOrNull?.let { put(control.key, it) }
        is Control.Choice -> {
          put(control.key, p.content)
          put(PanelControls.choiceIndex(control.key), control.options.indexOf(p.content))
        }
        is Control.Status,
        is Control.Text -> put(control.key, p.content)
        is Control.Action -> {}
      }
    }
  }

  /**
   * The `controls set` value for host action [name] that a document fired with [value] (a float, an
   * int, a string or null, as the player reports it), or null when it is none of [controls]' or not
   * a value the control takes. Numbers go back onto their step grid and range.
   */
  fun editOf(controls: List<Control>, name: String, value: Any?): JsonPrimitive? =
    when (val control = controls.firstOrNull { it.key == name }) {
      is Control.Number -> {
        // A float, as a document's buttons report it, or the text an exact field was given.
        val raw =
          (value as? kotlin.Number)?.toDouble() ?: (value as? String)?.trim()?.toDoubleOrNull()
        if (raw == null || !raw.isFinite()) null
        else {
          val snapped = control.min + Math.round((raw - control.min) / control.step) * control.step
          val clamped = snapped.coerceIn(control.min, control.max)
          if (control.integer) JsonPrimitive(Math.round(clamped)) else JsonPrimitive(clamped)
        }
      }
      // 1 or 0 from a native switch; `true` or `false` from a plugin document's rc:input/toggle.
      is Control.Toggle ->
        when (value) {
          is kotlin.Number -> JsonPrimitive(value.toInt() != 0)
          is Boolean -> JsonPrimitive(value)
          "true" -> JsonPrimitive(true)
          "false" -> JsonPrimitive(false)
          else -> null
        }
      is Control.Choice ->
        (value as? String)?.takeIf { it in control.options }?.let(::JsonPrimitive)
      is Control.Text ->
        (value as? String)
          ?.takeIf { control.maxLength == null || it.length <= control.maxLength }
          ?.let(::JsonPrimitive)
      is Control.Action -> JsonPrimitive(true)
      is Control.Status,
      null -> null
    }

  /** A default panel's height for [controls], in dp: a header and each group's height. */
  fun heightDp(controls: List<Control>): Int =
    16 + PanelControls.HEADER_DP + groups(controls).sumOf { groupHeightDp(it) }

  /** The panel's rows: each control on its own, but consecutive actions share a row of buttons. */
  internal fun groups(controls: List<Control>): List<List<Control>> = buildList {
    for (control in controls) {
      val last = lastOrNull()
      if (control is Control.Action && last != null && last.first() is Control.Action) {
        set(lastIndex, last + control)
      } else {
        add(listOf(control))
      }
    }
  }

  /**
   * A group's height in dp: a row, or for a choice its label and as many lines of chips as it wraps
   * to; buttons that don't fit one line wrap onto a second.
   */
  private fun groupHeightDp(group: List<Control>): Int =
    when (val first = group.first()) {
      is Control.Choice -> choiceHeightDp(first.options)
      is Control.Action ->
        if (group.sumOf { it.label.length + 5 } > 36) 2 * PanelControls.ROW_DP
        else PanelControls.ROW_DP
      is Control.Toggle -> PanelControls.TOGGLE_DP
      is Control.Status -> PanelControls.STATUS_DP
      else -> PanelControls.ROW_DP
    }

  /**
   * A choice's height: its label, then its chips as they wrap at the narrowest width a host plays a
   * panel ([NARROWEST_DP]), each estimated from its text. No taller than that, so a wider host
   * isn't left with a gap under the chips.
   */
  private fun choiceHeightDp(options: List<String>): Int {
    var lines = 1
    var used = 0
    for (option in options) {
      val chip = option.length * CHAR_DP + 24
      if (used > 0 && used + 6 + chip > NARROWEST_DP - 32) {
        lines++
        used = chip
      } else {
        used += (if (used > 0) 6 else 0) + chip
      }
    }
    // The label and padding, then each line of chips and the gap after it.
    return 28 + lines * 32
  }

  /** The narrowest a host plays a panel: sim.coo.ee's column. */
  private const val NARROWEST_DP = 320

  /** A generous width per character of a chip's 13sp text. */
  private const val CHAR_DP = 8

  /**
   * [document]'s height in dp, from its header, for a host that lays the player out before it
   * plays; null when it can't be read.
   */
  fun heightDp(document: ByteArray): Int? = runCatching {
    RcDocumentCodec.decode(document).header.height
  }
    .getOrNull()
    ?.takeIf { it > 0 }

  /** The default document for [panel]: its header, then each control in order. */
  fun capture(panel: JsonObject): ByteArray {
    val controls = controls(panel)
    val title = panel.string("title") ?: panel.string("id").orEmpty()
    return ControlPanelDocument.capture(ControlPanelDocument.WIDTH_DP, heightDp(controls)) {
      DefaultPanel(title, controls)
    }
  }

  /** The default panel: what a plugin gets without a document of its own. */
  @Composable
  @RemoteComposable
  fun DefaultPanel(title: String, controls: List<Control>) {
    RemoteColumn(modifier = RemoteModifier.fillMaxWidth().padding(8.rdp)) {
      PanelControls.Header(title)
      for (group in groups(controls)) {
        val row = RemoteModifier.fillMaxWidth().height(groupHeightDp(group).rdp)
        when (val control = group.first()) {
          is Control.Number ->
            if (control.exact) {
              PanelControls.ExactNumberField(
                control.key,
                control.label,
                control.min,
                control.max,
                control.step,
                row,
              )
            } else
              PanelControls.NumberControl(
                control.key,
                control.label,
                control.min,
                control.max,
                control.step,
                control.unit,
                control.integer,
                modifier = row,
                coarseStep = coarseStep(control),
              )
          is Control.Toggle -> PanelControls.ToggleControl(control.key, control.label, row)
          is Control.Choice ->
            PanelControls.ChoiceControl(control.key, control.label, control.options, row)
          is Control.Action ->
            PanelControls.ActionRow(row) {
              group.forEachIndexed { i, action ->
                PanelControls.ActionButton(action.key, action.label, primary = i == 0)
              }
            }
          is Control.Status -> PanelControls.StatusLine(control.key, control.label, row)
          is Control.Text -> PanelControls.TextField(control.key, control.label, row)
        }
      }
    }
  }

  /** A coarse step for long ranges, so the far end is ~20 presses away rather than thousands. */
  fun coarseStep(control: Control.Number): Double? {
    val span = control.max - control.min
    if (span / control.step <= 200) return null
    val target = span / 20
    val magnitude = 10.0.pow(floor(log10(target)))
    val nice = listOf(1.0, 2.0, 5.0, 10.0).map { it * magnitude }.first { it >= target - 1e-9 }
    val multiple = Math.round(nice / control.step).coerceAtLeast(1)
    return if (abs(multiple * control.step - nice) < 1e-9) nice else multiple * control.step
  }

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

  private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
}
