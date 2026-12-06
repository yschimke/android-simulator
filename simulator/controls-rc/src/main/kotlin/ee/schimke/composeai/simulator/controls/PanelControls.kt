@file:OptIn(ExperimentalRcCreationApi::class)

package ee.schimke.composeai.simulator.controls

import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.graphics.Color
import ee.schimke.composeai.rccreation.bridge.ExperimentalRcCreationApi
import ee.schimke.composeai.rccreation.bridge.RemoteInput
import ee.schimke.composeai.rccreation.compose.action.hostAction
import ee.schimke.composeai.rccreation.compose.layout.RemoteAlignment
import ee.schimke.composeai.rccreation.compose.layout.RemoteArrangement
import ee.schimke.composeai.rccreation.compose.layout.RemoteBox
import ee.schimke.composeai.rccreation.compose.layout.RemoteColumn
import ee.schimke.composeai.rccreation.compose.layout.RemoteComposable
import ee.schimke.composeai.rccreation.compose.layout.RemoteFlowRow
import ee.schimke.composeai.rccreation.compose.layout.RemoteRow
import ee.schimke.composeai.rccreation.compose.layout.RemoteText
import ee.schimke.composeai.rccreation.compose.modifier.RemoteModifier
import ee.schimke.composeai.rccreation.compose.modifier.RemoteRole
import ee.schimke.composeai.rccreation.compose.modifier.background
import ee.schimke.composeai.rccreation.compose.modifier.border
import ee.schimke.composeai.rccreation.compose.modifier.clickable
import ee.schimke.composeai.rccreation.compose.modifier.clip
import ee.schimke.composeai.rccreation.compose.modifier.fillMaxWidth
import ee.schimke.composeai.rccreation.compose.modifier.height
import ee.schimke.composeai.rccreation.compose.modifier.padding
import ee.schimke.composeai.rccreation.compose.modifier.size
import ee.schimke.composeai.rccreation.compose.modifier.width
import ee.schimke.composeai.rccreation.compose.shapes.RemoteRoundedCornerShape
import ee.schimke.composeai.rccreation.compose.state.RemoteBoolean
import ee.schimke.composeai.rccreation.compose.state.RemoteColor
import ee.schimke.composeai.rccreation.compose.state.RemoteFloat
import ee.schimke.composeai.rccreation.compose.state.RemoteInt
import ee.schimke.composeai.rccreation.compose.state.RemoteString
import ee.schimke.composeai.rccreation.compose.state.createThemedRemoteColor
import ee.schimke.composeai.rccreation.compose.state.rdp
import ee.schimke.composeai.rccreation.compose.state.rf
import ee.schimke.composeai.rccreation.compose.state.ri
import ee.schimke.composeai.rccreation.compose.state.rs
import ee.schimke.composeai.rccreation.compose.state.rsp
import ee.schimke.composeai.rccreation.compose.state.selectIfGt
import ee.schimke.composeai.rccreation.compose.state.selectIfLt
import ee.schimke.composeai.rccreation.compose.text.RemoteFontWeight
import ee.schimke.composeai.rccreation.compose.text.RemoteTextAlign
import ee.schimke.composeai.rccreation.compose.text.RemoteTextOverflow
import ee.schimke.composeai.rcplayer.protocol.RcInputs

/**
 * The components a plugin writes its control panel with, as a whole Remote Compose document
 * ([NativeControlPanelDocument]). Each is bound to a control key of the panel's spec: it shows that
 * key's named value and reports an edit as a host action named for the key. Lay them out however
 * suits the plugin: in rows, cards, beside its own text and drawing.
 *
 * All but [TextField] are plain Remote Compose (layout, text, clicks), so every player draws and
 * drives them alike. A document can't take typed input, so [TextField] is the one custom control:
 * an `rc:input/text` component the host draws.
 */
object PanelControls {
  const val ROW_DP = 64
  /** A toggle's row: a line of text beside a switch. */
  const val TOGGLE_DP = 48
  /** A status's row: a label over a line of text. */
  const val STATUS_DP = 52
  const val HEADER_DP = 32
  private const val BUTTON_DP = 36
  private const val GAP_DP = 6

  /** A slider's value label: wide enough for "-179.99999 °" at 14 sp. */
  private const val VALUE_DP = 120

  private val ACCENT = Color(0xFF3567E8)
  private val ACCENT_DARK = Color(0xFF8AB4F8)
  private val ON_ACCENT_DARK = Color(0xFF0B1F44)
  private val TRACK = Color(0xFFDADCE0)
  private val TRACK_DARK = Color(0xFF3C4043)
  private val MUTED = Color(0xFF646A73)
  private val MUTED_DARK = Color(0xFF9AA0A6)
  private val TEXT = Color(0xFF1B1F24)
  private val TEXT_DARK = Color(0xFFE6E8EB)

  /**
   * The accent: filled buttons, a toggle that's on, a chosen option. Lighter in the dark theme, so
   * an outlined button reads on a dark card.
   */
  val accent: RemoteColor
    get() = themed(ACCENT, ACCENT_DARK)

  /** Text and thumbs on the accent: white, or dark on the dark theme's lighter accent. */
  val onAccent: RemoteColor
    get() = themed(Color.White, ON_ACCENT_DARK)

  /** Body text, for the player's light or dark theme. */
  val text: RemoteColor
    get() = themed(TEXT, TEXT_DARK)

  /** Labels and secondary text. */
  val muted: RemoteColor
    get() = themed(MUTED, MUTED_DARK)

  /** Tracks, unselected chips, quiet backgrounds. */
  val track: RemoteColor
    get() = themed(TRACK, TRACK_DARK)

  private fun themed(light: Color, dark: Color): RemoteColor =
    RemoteColor.createThemedRemoteColor(0, 0, light, dark)

  /** The named integer a host sets to a choice's chosen option's index. */
  fun choiceIndex(key: String): String = "$key#index"

  /** Control [key]'s value as the host last set it, as a float (a number control's). */
  @Composable
  fun floatValue(key: String): RemoteFloat =
    remember(key) { RemoteFloat.createNamedRemoteFloat(key, 0f) }

  /**
   * Control [key]'s value as the host last set it, as text (a status, text or choice control's).
   */
  @Composable
  fun textValue(key: String): RemoteString =
    remember(key) { RemoteString.createNamedRemoteString(key, "") }

  /** Control [key]'s value as the host last set it, as a boolean (a toggle's). */
  @Composable
  fun booleanValue(key: String): RemoteBoolean =
    remember(key) { RemoteBoolean.createNamedRemoteBoolean(key, false) }

  /** Whether the app is using the panel's service now. */
  @Composable fun active(): RemoteBoolean = booleanValue(NativeControlPanelDocument.ACTIVE)

  /** The panel's title and whether the app is using it: what every host used to draw itself. */
  @Composable
  @RemoteComposable
  fun Header(title: String, modifier: RemoteModifier = RemoteModifier) {
    val active = active()
    RemoteRow(
      modifier = modifier.fillMaxWidth().height(HEADER_DP.rdp).padding(horizontal = 8.rdp),
      horizontalArrangement = RemoteArrangement.SpaceBetween,
      verticalAlignment = RemoteAlignment.CenterVertically,
    ) {
      RemoteText(title.rs, color = text, fontSize = 16.rsp, fontWeight = RemoteFontWeight(600))
      RemoteText(
        active.select("in use".rs, "not in use".rs),
        color = active.select(accent, muted),
        fontSize = 12.rsp,
      )
    }
  }

  @Composable
  @RemoteComposable
  fun Label(label: String, modifier: RemoteModifier = RemoteModifier) {
    RemoteText(label.rs, modifier = modifier, color = muted, fontSize = 12.rsp)
  }

  /**
   * A number: its label and value, a bar filled to its place in [min]..[max], and − and + buttons
   * that report the value a [step] lower or higher (and, for a [coarseStep], buttons labelled with
   * it: −1k, +1k).
   */
  @Composable
  @RemoteComposable
  fun NumberControl(
    key: String,
    label: String,
    min: Double,
    max: Double,
    step: Double,
    unit: String? = null,
    integer: Boolean = true,
    modifier: RemoteModifier = RemoteModifier.fillMaxWidth().height(ROW_DP.rdp),
    coarseStep: Double? = null,
  ) {
    val value = floatValue(key)
    val lo = min.toFloat().rf
    val hi = max.toFloat().rf
    fun clamp(v: RemoteFloat) = selectIfGt(v, hi, hi, selectIfLt(v, lo, lo, v))
    val fraction = (clamp(value) - lo) / (max - min).toFloat()
    val steps = listOfNotNull(coarseStep, step)
    val shown =
      (if (integer) value.toRemoteInt().toRemoteString() else value.toRemoteString()) +
        (unit?.let { " $it" } ?: "")
    RemoteColumn(modifier = modifier.padding(horizontal = 8.rdp, vertical = 4.rdp)) {
      RemoteRow(
        modifier = RemoteModifier.fillMaxWidth(),
        horizontalArrangement = RemoteArrangement.SpaceBetween,
      ) {
        Label(label)
        // A fixed width, end-aligned: the value is a dynamic string, and a player that measures
        // it once (at the value it starts with) otherwise clips a longer one ("51." for 51.5074).
        RemoteText(
          shown,
          modifier = RemoteModifier.width(VALUE_DP.rdp),
          color = text,
          fontSize = 14.rsp,
          textAlign = RemoteTextAlign.End,
        )
      }
      // Gaps are spacers rather than the row's spacing: the TypeScript player leaves a row's
      // spacing out when it shares the rest among weights, so the last button would be clipped.
      RemoteRow(
        modifier = RemoteModifier.fillMaxWidth().padding(top = 4.rdp),
        verticalAlignment = RemoteAlignment.CenterVertically,
      ) {
        for (s in steps) {
          StepButton(key, if (s == step) "−" else "−" + stepLabel(s), clamp(value - s.toFloat()))
          RemoteBox(modifier = RemoteModifier.width(GAP_DP.rdp))
        }
        // The bar takes what the buttons leave of the row, however wide the host plays it.
        RemoteBox(
          modifier =
            RemoteModifier.weight(1f.rf)
              .height(8.rdp)
              .clip(RemoteRoundedCornerShape(4.rdp))
              .background(track),
        ) {
          RemoteBox(
            modifier = RemoteModifier.fillMaxWidth(fraction).height(8.rdp).background(accent),
          )
        }
        for (s in steps.reversed()) {
          RemoteBox(modifier = RemoteModifier.width(GAP_DP.rdp))
          StepButton(key, if (s == step) "+" else "+" + stepLabel(s), clamp(value + s.toFloat()))
        }
      }
    }
  }

  /** A coarse step as a button shows it: 1000 as 1k, 2500 as 2.5k, 100 as 100. */
  internal fun stepLabel(step: Double): String {
    fun plain(v: Double) =
      if (v == Math.rint(v)) v.toLong().toString()
      else v.toBigDecimal().stripTrailingZeros().toPlainString()
    return when {
      step >= 1_000_000 -> plain(step / 1_000_000) + "M"
      step >= 1_000 -> plain(step / 1_000) + "k"
      else -> plain(step)
    }
  }

  /** A round button reporting [next] as control [key]'s new value. */
  @Composable
  @RemoteComposable
  fun StepButton(key: String, label: String, next: RemoteFloat) {
    RemoteBox(
      modifier =
        RemoteModifier.size(BUTTON_DP.rdp)
          .clip(RemoteRoundedCornerShape((BUTTON_DP / 2).rdp))
          .border(1.rdp, accent, RemoteRoundedCornerShape((BUTTON_DP / 2).rdp))
          .clickable(hostAction(key.rs, next), role = RemoteRole.Button),
      contentAlignment = RemoteAlignment.Center,
    ) {
      // − and + alone are large; a coarse step's amount is smaller, to fit the button.
      val size =
        when {
          label.length <= 1 -> 18
          label.length <= 3 -> 11
          else -> 10
        }
      RemoteText(label.rs, color = accent, fontSize = size.rsp)
    }
  }

  /** A toggle: its label and a switch; the whole row flips it. */
  @Composable
  @RemoteComposable
  fun ToggleControl(
    key: String,
    label: String,
    modifier: RemoteModifier = RemoteModifier.fillMaxWidth().height(TOGGLE_DP.rdp),
  ) {
    val on = booleanValue(key)
    RemoteRow(
      modifier =
        modifier
          .padding(horizontal = 8.rdp)
          .clickable(hostAction(key.rs, on.select(0.ri, 1.ri)), role = RemoteRole.Switch),
      horizontalArrangement = RemoteArrangement.SpaceBetween,
      verticalAlignment = RemoteAlignment.CenterVertically,
    ) {
      RemoteText(label.rs, color = text, fontSize = 14.rsp)
      Switch(on)
    }
  }

  /** A switch drawn for [on]: no action of its own (put it in a clickable row). */
  @Composable
  @RemoteComposable
  fun Switch(on: RemoteBoolean) {
    RemoteBox(
      modifier =
        RemoteModifier.width(44.rdp)
          .height(24.rdp)
          .clip(RemoteRoundedCornerShape(12.rdp))
          .background(on.select(accent, track)),
      contentAlignment = RemoteAlignment.CenterStart,
    ) {
      // The thumb, pushed right by the track's free width when on.
      RemoteBox(
        modifier =
          RemoteModifier.padding(start = on.select(22.rdp, 2.rdp))
            .size(20.rdp)
            .clip(RemoteRoundedCornerShape(10.rdp))
            .background(RemoteColor(Color.White)),
      )
    }
  }

  /** A choice: its label over a chip per option, wrapping; a chip reports its option. */
  @Composable
  @RemoteComposable
  fun ChoiceControl(
    key: String,
    label: String,
    options: List<String>,
    modifier: RemoteModifier = RemoteModifier.fillMaxWidth().height(ROW_DP.rdp),
  ) {
    RemoteColumn(modifier = modifier.padding(horizontal = 8.rdp, vertical = 4.rdp)) {
      Label(label)
      Chips(key, options, RemoteModifier.fillMaxWidth().padding(top = 4.rdp))
    }
  }

  /** Control [key]'s options as chips, the chosen one filled. */
  @Composable
  @RemoteComposable
  fun Chips(key: String, options: List<String>, modifier: RemoteModifier = RemoteModifier) {
    val chosen = remember(key) { RemoteInt.createNamedRemoteInt(choiceIndex(key), -1) }
    RemoteFlowRow(
      modifier = modifier,
      horizontalArrangement = RemoteArrangement.spacedBy(GAP_DP.rdp),
      verticalArrangement = RemoteArrangement.spacedBy(GAP_DP.rdp),
    ) {
      options.forEachIndexed { index, option ->
        val selected = chosen.isEqualTo(index.ri)
        RemoteBox(
          modifier =
            RemoteModifier.clip(RemoteRoundedCornerShape(14.rdp))
              .background(selected.select(accent, track))
              .clickable(hostAction(key.rs, option.rs), role = RemoteRole.Button)
              .padding(horizontal = 12.rdp, vertical = 5.rdp),
        ) {
          RemoteText(
            option.rs,
            color = selected.select(onAccent, text),
            fontSize = 13.rsp,
          )
        }
      }
    }
  }

  /** Buttons in a row, left to right. */
  @Composable
  @RemoteComposable
  fun ActionRow(
    modifier: RemoteModifier = RemoteModifier.fillMaxWidth().height(ROW_DP.rdp),
    inset: Boolean = true,
    content: @Composable @RemoteComposable () -> Unit,
  ) {
    // Wraps, so a panel's buttons share a line until they run out of room. A row inside a card
    // that already pads its content passes inset = false.
    RemoteFlowRow(
      modifier = modifier.padding(horizontal = (if (inset) 8 else 0).rdp, vertical = 6.rdp),
      horizontalArrangement = RemoteArrangement.spacedBy(GAP_DP.rdp),
      verticalArrangement = RemoteArrangement.spacedBy(GAP_DP.rdp),
    ) {
      content()
    }
  }

  /** A button firing action [key]: filled, or outlined when not [primary]. */
  @Composable
  @RemoteComposable
  fun ActionButton(key: String, label: String, primary: Boolean = true) {
    val shape = RemoteRoundedCornerShape(18.rdp)
    RemoteBox(
      modifier =
        RemoteModifier.clip(shape)
          .then(
            if (primary) RemoteModifier.background(accent)
            else RemoteModifier.border(1.rdp, accent, shape),
          )
          .clickable(hostAction(key.rs), role = RemoteRole.Button)
          .padding(horizontal = 12.rdp, vertical = 7.rdp),
    ) {
      RemoteText(
        label.rs,
        color = if (primary) onAccent else accent,
        fontSize = 14.rsp,
      )
    }
  }

  /** A status: its label over the line of text the panel reports. */
  @Composable
  @RemoteComposable
  fun StatusLine(
    key: String,
    label: String,
    modifier: RemoteModifier = RemoteModifier.fillMaxWidth().height(STATUS_DP.rdp),
  ) {
    RemoteColumn(modifier = modifier.padding(horizontal = 8.rdp, vertical = 6.rdp)) {
      Label(label)
      RemoteText(
        textValue(key),
        color = text,
        fontSize = 16.rsp,
        maxLines = 1,
        overflow = RemoteTextOverflow.Ellipsis,
      )
    }
  }

  /**
   * Free text: the one custom control, an `rc:input/text` component the host draws, as a document
   * can't take typed input. It sends once the field loses focus.
   */
  @Composable
  @RemoteComposable
  fun TextField(
    key: String,
    label: String,
    modifier: RemoteModifier = RemoteModifier.fillMaxWidth().height(ROW_DP.rdp),
  ) {
    RemoteInput(RcInputs.text(key, label, ""), textValue(key), modifier)
  }

  /**
   * A number typed in exactly, for an integer range wider than a float holds exactly (beyond ±2^24,
   * where a float's −1 and +1 are lost): a custom `rc:input/number` showing the named text value of
   * [key].
   */
  @Composable
  @RemoteComposable
  fun ExactNumberField(
    key: String,
    label: String,
    min: Double,
    max: Double,
    step: Double,
    modifier: RemoteModifier = RemoteModifier.fillMaxWidth().height(ROW_DP.rdp),
  ) {
    RemoteInput(RcInputs.number(key, label, min, min, max, step), textValue(key), modifier)
  }
}
