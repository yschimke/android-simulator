@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.simulator.controls

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.RemoteInput
import ee.schimke.composeai.rccreation.common.RcProfiles
import ee.schimke.composeai.rccreation.compose.action.hostAction
import ee.schimke.composeai.rccreation.compose.capture.Profile
import ee.schimke.composeai.rccreation.compose.capture.RemoteCreationDisplayInfo
import ee.schimke.composeai.rccreation.compose.capture.RemoteDensityBehavior
import ee.schimke.composeai.rccreation.compose.capture.captureCommonRemoteDocument
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.RemoteRole
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.clickable
import ee.schimke.composeai.rccreation.compose.modifier.clip
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxWidth
import ee.schimke.composeai.rccreation.compose.modifier.height
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.shapes.RemoteRoundedCornerShape
import ee.schimke.composeai.rccreation.compose.state.RemoteColor
import ee.schimke.composeai.rccreation.compose.state.RemoteString
import ee.schimke.composeai.rccreation.compose.state.createThemedRemoteColor
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rccreation.compose.state.rsp
import ee.schimke.composeai.rcplayer.protocol.RcInput
import ee.schimke.composeai.rcplayer.protocol.RcInputField
import ee.schimke.composeai.rcplayer.protocol.RcInputs
import ee.schimke.composeai.rcplayer.protocol.rcInputValueIsValid
import ee.schimke.composeai.rcplayer.protocol.requireValid
import kotlin.math.abs
import kotlin.math.roundToLong
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull

/**
 * A simulator control panel, as the `controls` command and event describe it (`{id, title,
 * controls: [{key, label, type, min, max, step, unit, options, maxLength, group}], values}`),
 * written as a Remote Compose document with rc-players' Compose Multiplatform creation API.
 *
 * Every control becomes a `RemoteInput` (the `rc:input/…:v1` contract) whose value is the named
 * string `<key>`: a player host sets it to keep the control in step with the simulator, and the
 * input's change (`key`, `value`) is what the host sends back as `controls` `set`. An `action`
 * control is a button that fires the host action `<key>`. So the document depends only on the
 * panel's controls, never on its values: it is captured once per panel and played for as long as
 * the panel lasts.
 *
 * |control                                                        |input                                     |
 * |---------------------------------------------------------------|------------------------------------------|
 * |`integer`, `number` with 1–10,000 steps between `min` and `max`|`rc:input/range:v1`                       |
 * |`integer`, `number` with more                                  |`rc:input/number:v1`, bounded and stepped |
 * |`toggle`                                                       |`rc:input/toggle:v1`                      |
 * |`choice`                                                       |`rc:input/choice:v1`                      |
 * |`text`                                                         |`rc:input/text:v1`                        |
 * |`action`                                                       |a clickable box firing host action `<key>`|
 */
object ControlPanelDocument {
  /** Width of the document, in dp: one column of controls. */
  const val WIDTH_DP = 360

  /** An action button's fill: the hosts' accent. */
  private val ACTION_COLOR = Color(0xFF3567E8)

  /** A status line's label: the hosts' muted text. */
  private val STATUS_LABEL_COLOR = Color(0xFF646A73)
  private val STATUS_LABEL_COLOR_DARK = Color(0xFF9AA0A6)
  private val TEXT_COLOR = Color(0xFF1B1F24)
  private val TEXT_COLOR_DARK = Color(0xFFE6E8EB)

  /**
   * A color for the player's light or dark theme (a `ColorTheme`: the TypeScript player picks by
   * `setTheme`, the CMP player by its own), so a status line reads on either panel background.
   */
  private fun themed(light: Color, dark: Color): RemoteColor =
    RemoteColor.createThemedRemoteColor(0, 0, light, dark)

  /** Height of one input row, in dp. */
  private const val ROW_DP = 64

  /**
   * AndroidX's profile with its experimental operations: `RemoteInput` is a custom component
   * (`LAYOUT_CUSTOM`), which the plain AndroidX profile does not have.
   */
  private val PROFILE: ee.schimke.composeai.rccreation.common.Profile =
    Profile(profileFlags = RcProfiles.PROFILE_ANDROIDX or RcProfiles.PROFILE_EXPERIMENTAL)

  /** One control, read from the panel's JSON. */
  sealed interface Control {
    val key: String
    val label: String

    /**
     * [maxLength] is a `text` control's limit, which the `rc:input` contract has no property for:
     * the host holds an edit to it ([typedValue]) rather than the input.
     */
    data class Input(val input: RcInputField, val maxLength: Int? = null) : Control {
      override val key: String
        get() = input.key

      override val label: String
        get() = input.label
    }

    data class Action(override val key: String, override val label: String) : Control

    /**
     * Read-only output: [label] over the named string `<key>`, which the host sets from the panel's
     * values like any other control's, and which no one edits.
     */
    data class Status(override val key: String, override val label: String) : Control
  }

  /** [panel]'s controls, as the document will hold them; controls of unknown type are left out. */
  fun controls(panel: JsonObject): List<Control> {
    val values = panel["values"] as? JsonObject
    return (panel["controls"] as? JsonArray).orEmpty().mapNotNull { element ->
      val spec = element as? JsonObject ?: return@mapNotNull null
      val key = spec.string("key") ?: return@mapNotNull null
      val label =
        (spec.string("label") ?: key).let { base ->
          spec.string("unit")?.let { "$base ($it)" } ?: base
        }
      runCatching { control(key, label, spec, values?.get(key)) }.getOrNull()
    }
  }

  private fun control(key: String, label: String, spec: JsonObject, value: JsonElement?): Control? =
    when (spec.string("type")) {
      "number",
      "integer" -> {
        val min = spec.double("min") ?: return null
        val max = spec.double("max") ?: return null
        val step = spec.double("step")?.takeIf { it > 0 } ?: 1.0
        val intervals = (max - min) / step
        val start =
          (value as? JsonPrimitive)?.doubleOrNull?.takeIf { it in min..max }
            ?: min.coerceAtLeast(0.0).coerceAtMost(max)
        val aligned = abs(intervals - intervals.roundToLong()) < 1e-6
        if (aligned && intervals.roundToLong() in 1..10_000) {
          Control.Input(
            RcInputs.range(key, label, snap(start, min, step), min, max, step).canonical(),
          )
        } else {
          Control.Input(
            RcInputs.number(key, label, snap(start, min, step).coerceIn(min, max), min, max, step)
              .canonical(),
          )
        }
      }
      "toggle" ->
        Control.Input(
          RcInputs.toggle(key, label, (value as? JsonPrimitive)?.booleanOrNull == true),
        )
      "choice" -> {
        val options =
          (spec["options"] as? JsonArray).orEmpty().mapNotNull {
            (it as? JsonPrimitive)?.contentOrNull
          }
        val current = (value as? JsonPrimitive)?.contentOrNull?.takeIf { it in options }
        Control.Input(RcInputs.choice(key, label, options, current ?: options.first()))
      }
      "text" -> {
        val maxLength = (spec["maxLength"] as? JsonPrimitive)?.intOrNull?.takeIf { it > 0 }
        val current = (value as? JsonPrimitive)?.contentOrNull.orEmpty()
        Control.Input(
          RcInputs.text(key, label, maxLength?.let { current.take(it) } ?: current),
          maxLength,
        )
      }
      "action" -> Control.Action(key, spec.string("label") ?: key)
      "status" -> Control.Status(key, label)
      else -> null
    }

  /** This field with its number in the spelling [inputValue] gives the host, `72` not `72.0`. */
  private fun RcInputField.canonical(): RcInputField =
    copy(value = jsonNumber(value.toDouble())).also { it.requireValid() }

  private fun snap(value: Double, min: Double, step: Double): Double =
    min + ((value - min) / step).roundToLong() * step

  /**
   * [value] as the string an input carries (`rc:input/…` values are strings in JSON-number
   * spelling), or null when it is not one this control can show.
   */
  fun inputValue(control: Control, value: JsonElement?): String? {
    if (control is Control.Status) return (value as? JsonPrimitive)?.contentOrNull
    if (control !is Control.Input) return null
    val primitive = value as? JsonPrimitive ?: return null
    val field = control.input
    val text =
      when (field.kind.config) {
        RcInput.TOGGLE -> primitive.booleanOrNull?.toString() ?: return null
        RcInput.RANGE,
        RcInput.NUMBER -> {
          val d = primitive.doubleOrNull ?: return null
          val snapped = field.step?.let { s -> snap(d, field.minimum ?: 0.0, s) } ?: d
          jsonNumber(snapped)
        }
        else -> primitive.contentOrNull ?: return null
      }
    return text.takeIf {
      rcInputValueIsValid(
        field.kind.config,
        it,
        field.options,
        field.minimum,
        field.maximum,
        field.step,
      )
    }
  }

  /**
   * An input's [raw] edit as the JSON value `controls` `set` takes for [control] (a number, a
   * boolean or a string), or null while it is not one the input accepts (an empty or half-typed
   * number, say), which the host does not send.
   */
  fun typedValue(control: Control.Input, raw: String): JsonPrimitive? {
    val field = control.input
    if (
      !rcInputValueIsValid(
        field.kind.config,
        raw,
        field.options,
        field.minimum,
        field.maximum,
        field.step,
      )
    ) {
      return null
    }
    return when (field.kind.config) {
      RcInput.TOGGLE -> raw.toBooleanStrictOrNull()?.let(::JsonPrimitive)
      RcInput.RANGE,
      RcInput.NUMBER -> raw.toDoubleOrNull()?.let(::JsonPrimitive)
      else ->
        if (control.maxLength != null && raw.length > control.maxLength) null
        else JsonPrimitive(raw)
    }
  }

  /** [d] in JSON-number spelling, as short as it reads back exactly. */
  fun jsonNumber(d: Double): String =
    if (d == Math.rint(d) && abs(d) < 1e15) d.toLong().toString()
    else
      java.math.BigDecimal(d).round(java.math.MathContext(12)).stripTrailingZeros().toPlainString()

  /**
   * Captures [content] as a panel document, for a plugin that supplies its own
   * (`ControlPanel.document()`): run it where the plugin is built (a Gradle task, a test that
   * writes the resource) and ship the bytes. Inside [content], [value] is a control's live value
   * and `RemoteInput`s keyed by control keys send edits back, as the generated document does.
   */
  fun capture(
    widthDp: Int,
    heightDp: Int,
    content: @Composable @RemoteComposable () -> Unit,
  ): ByteArray = runBlocking {
    captureCommonRemoteDocument(
      RemoteCreationDisplayInfo(
        widthDp,
        heightDp,
        160,
        // Sizes in dp and sp, so a player scales the document's own text and spacing to its
        // screen as it does the inputs it draws.
        densityBehavior = RemoteDensityBehavior.Dp,
      ),
      profile = PROFILE,
      content = content,
    )
  }

  /**
   * The live value of the control [key], as the host sets it: a named string, in JSON-number
   * spelling for numbers and `true`/`false` for toggles. Pass it to a `RemoteInput` keyed [key] so
   * the input both shows and returns it, or to `RemoteText` to show it.
   */
  @Composable
  fun value(key: String, initial: String = ""): RemoteString =
    remember(key) { RemoteString.createNamedRemoteString(key, initial) }

  /**
   * Captures [panel] as a document: its controls only, since every host shows the panel's title and
   * whether the app is using it around the document.
   */
  fun capture(panel: JsonObject): ByteArray {
    val controls = controls(panel)
    val height = 16 + controls.size * ROW_DP
    return capture(WIDTH_DP, height) { Panel(controls) }
  }

  @Composable
  @RemoteComposable
  private fun Panel(controls: List<Control>) {
    RemoteColumn(modifier = RemoteModifier.fillMaxWidth().padding(8.rdp)) {
      for (control in controls) {
        when (control) {
          is Control.Input -> {
            val field = control.input
            val value =
              remember(field.key) { RemoteString.createNamedRemoteString(field.key, field.value) }
            RemoteInput(field, value, RemoteModifier.fillMaxWidth().height(ROW_DP.rdp))
          }
          is Control.Status -> {
            // The label, small, over the live text the panel reports.
            val text =
              remember(control.key) { RemoteString.createNamedRemoteString(control.key, "") }
            RemoteColumn(
              modifier = RemoteModifier.fillMaxWidth().height(ROW_DP.rdp).padding(8.rdp),
            ) {
              RemoteText(
                control.label.rs,
                color = themed(STATUS_LABEL_COLOR, STATUS_LABEL_COLOR_DARK),
                fontSize = 12.rsp,
              )
              RemoteText(text, color = themed(TEXT_COLOR, TEXT_COLOR_DARK), fontSize = 16.rsp)
            }
          }
          is Control.Action ->
            // A filled, rounded button: the action's label, which fires host action `<key>`.
            RemoteBox(modifier = RemoteModifier.fillMaxWidth().height(ROW_DP.rdp).padding(8.rdp)) {
              RemoteBox(
                modifier =
                  RemoteModifier.clip(RemoteRoundedCornerShape(20.rdp))
                    .background(RemoteColor(ACTION_COLOR))
                    .clickable(hostAction(control.key.rs), role = RemoteRole.Button)
                    .padding(horizontal = 20.rdp, vertical = 10.rdp),
              ) {
                RemoteText(control.label.rs, color = RemoteColor(Color.White), fontSize = 16.rsp)
              }
            }
        }
      }
    }
  }

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

  private fun JsonObject.double(key: String): Double? = (this[key] as? JsonPrimitive)?.doubleOrNull
}
