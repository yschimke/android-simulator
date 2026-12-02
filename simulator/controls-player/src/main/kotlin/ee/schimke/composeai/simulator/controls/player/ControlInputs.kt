package ee.schimke.composeai.simulator.controls.player

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableDoubleStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import ee.schimke.composeai.rcplayer.compose.RcCustomComponent
import ee.schimke.composeai.rcplayer.compose.RcCustomComponentRegistry
import ee.schimke.composeai.rcplayer.compose.RcCustomContent
import ee.schimke.composeai.rcplayer.protocol.RcInput
import ee.schimke.composeai.simulator.controls.ControlPanelDocument
import kotlin.math.roundToLong

/**
 * The desktop Controls window's renderers for a panel document's `rc:input` controls, in place of
 * rc-players' stock `rcInputComponents`: the same `rc:input/…:v1` contract (label, value, bounds,
 * step, options; edits written back through VALUE_RETURN), but each control sends its value to the
 * simulator once a person has finished with it, through [commit]:
 * - a number or text field when it loses focus, or on Enter, so `1.` on its way to `1.5` is never
 *   sent, and the field is never reset under someone typing;
 * - a slider when the drag or tap ends;
 * - a toggle or a choice when it is clicked.
 *
 * While a field is not being edited it shows the document's value, which the window keeps as the
 * simulator reports it.
 */
fun controlInputComponents(commit: (key: String, raw: String) -> Unit) =
  RcCustomComponentRegistry(
    RcInput.TEXT to field(commit, numeric = false),
    RcInput.NUMBER to field(commit, numeric = true),
    RcInput.RANGE to range(commit),
    RcInput.TOGGLE to toggle(commit),
    RcInput.CHOICE to choice(commit),
  )

private val Edge = Color(0xFFB0B4BA)
private val Accent = Color(0xFF3567E8)

/** The control's label above its editor, as the stock inputs lay one out. */
@Composable
private fun Labelled(
  component: RcCustomComponent,
  modifier: Modifier,
  showLabel: Boolean = true,
  content: @Composable () -> Unit,
) {
  Column(modifier.padding(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
    if (showLabel && component.integer(RcInput.CHROME) != 1) {
      BasicText(component.text(RcInput.LABEL))
    }
    content()
  }
}

/** Writes [raw] back through the input's return channel and hands it to [commit]. */
private fun RcCustomComponent.send(commit: (String, String) -> Unit, raw: String) {
  val key = text(RcInput.KEY)
  if (key.isBlank()) return
  returnText(RcInput.VALUE_RETURN, raw)
  commit(key, raw)
}

private fun field(commit: (String, String) -> Unit, numeric: Boolean): RcCustomContent =
  { component, modifier ->
    val documentValue = component.text(RcInput.VALUE)
    var text by remember { mutableStateOf(documentValue) }
    var focused by remember { mutableStateOf(false) }
    var dirty by remember { mutableStateOf(false) }
    // The simulator's value, whenever no one is editing it.
    LaunchedEffect(documentValue, focused) { if (!focused && !dirty) text = documentValue }
    val focus = LocalFocusManager.current
    val finish = {
      if (dirty) {
        dirty = false
        if (text != documentValue) component.send(commit, text)
      }
    }
    Labelled(component, modifier) {
      BasicTextField(
        value = text,
        onValueChange = {
          text = it
          dirty = true
        },
        singleLine = true,
        keyboardOptions =
          KeyboardOptions(
            keyboardType = if (numeric) KeyboardType.Decimal else KeyboardType.Text,
            imeAction = ImeAction.Done,
          ),
        keyboardActions = KeyboardActions(onDone = { focus.clearFocus() }),
        modifier =
          Modifier.fillMaxWidth()
            .semantics { contentDescription = component.text(RcInput.LABEL) }
            .border(1.dp, if (focused) Accent else Edge, RoundedCornerShape(4.dp))
            .padding(horizontal = 6.dp, vertical = 4.dp)
            .onFocusChanged {
              if (focused && !it.isFocused) finish()
              focused = it.isFocused
            }
            .onPreviewKeyEvent {
              if (
                it.type == KeyEventType.KeyDown &&
                  (it.key == Key.Enter || it.key == Key.NumPadEnter)
              ) {
                finish()
                focus.clearFocus()
                true
              } else false
            },
      )
    }
  }

private fun range(commit: (String, String) -> Unit): RcCustomContent = { component, modifier ->
  val min = component.text(RcInput.MIN).toDoubleOrNull() ?: 0.0
  val max = component.text(RcInput.MAX).toDoubleOrNull() ?: 100.0
  val step = component.text(RcInput.STEP).toDoubleOrNull()?.takeIf { it > 0 } ?: 1.0
  val documentValue = component.text(RcInput.VALUE).toDoubleOrNull() ?: min
  var dragging by remember { mutableStateOf(false) }
  // A Double on the step grid, as the simulator takes it: a Float would send 1.4 as 1.39999997616.
  var value by remember { mutableDoubleStateOf(documentValue) }
  LaunchedEffect(documentValue, dragging) { if (!dragging) value = documentValue }
  fun at(x: Float, width: Float): Double {
    val fraction = (x / width.coerceAtLeast(1f)).coerceIn(0f, 1f)
    val raw = min + fraction * (max - min)
    // Rounded to the step's own precision, so 0.1 steps land on 1.4, not 1.4000000000000001.
    val snapped = min + ((raw - min) / step).roundToLong() * step
    return java.math
      .BigDecimal(snapped)
      .round(java.math.MathContext(12))
      .toDouble()
      .coerceIn(min, max)
  }
  // The gesture handlers below outlive this composition (they restart only for new bounds), so
  // what they compare against and write through must be read fresh, not captured once.
  val latestValue by rememberUpdatedState(documentValue)
  val latestComponent by rememberUpdatedState(component)
  fun finish() {
    val raw = ControlPanelDocument.jsonNumber(value)
    if (value != latestValue) latestComponent.send(commit, raw)
  }
  // The slider's caption carries its value: `Heart rate (bpm): 72`.
  Labelled(component, modifier, showLabel = false) {
    BasicText(
      "${component.text(RcInput.LABEL)}: ${ControlPanelDocument.jsonNumber(value)}",
    )
    Canvas(
      Modifier.fillMaxWidth()
        .height(24.dp)
        .semantics { contentDescription = component.text(RcInput.LABEL) }
        .pointerInput(min, max, step) {
          detectTapGestures { offset ->
            value = at(offset.x, size.width.toFloat())
            finish()
          }
        }
        .pointerInput(min, max, step) {
          detectHorizontalDragGestures(
            onDragStart = { dragging = true },
            onDragEnd = {
              dragging = false
              finish()
            },
            onDragCancel = { dragging = false },
          ) { change, _ ->
            value = at(change.position.x, size.width.toFloat())
          }
        },
    ) {
      val y = size.height / 2
      val fraction = if (max > min) ((value - min) / (max - min)).toFloat() else 0f
      val track = 4.dp.toPx()
      val thumb = 8.dp.toPx()
      val x = (size.width * fraction).coerceIn(thumb, size.width - thumb)
      drawLine(Edge, Offset(0f, y), Offset(size.width, y), strokeWidth = track)
      drawLine(Accent, Offset(0f, y), Offset(x, y), strokeWidth = track)
      drawCircle(Accent, radius = thumb, center = Offset(x, y))
    }
  }
}

private fun toggle(commit: (String, String) -> Unit): RcCustomContent = { component, modifier ->
  val on = component.text(RcInput.VALUE) == "true"
  Labelled(component, modifier) {
    Row(
      Modifier.semantics { contentDescription = component.text(RcInput.LABEL) }
        .clickable { component.send(commit, (!on).toString()) },
      verticalAlignment = Alignment.CenterVertically,
      horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
      Box(
        Modifier.size(width = 36.dp, height = 20.dp)
          .background(if (on) Accent else Edge, RoundedCornerShape(10.dp))
          .padding(2.dp),
        contentAlignment = if (on) Alignment.CenterEnd else Alignment.CenterStart,
      ) {
        Box(Modifier.size(16.dp).background(Color.White, CircleShape))
      }
      BasicText(if (on) "On" else "Off")
    }
  }
}

private fun choice(commit: (String, String) -> Unit): RcCustomContent = { component, modifier ->
  val options = component.text(RcInput.OPTIONS).split('\n').filter { it.isNotEmpty() }
  val selected = component.text(RcInput.VALUE)
  Labelled(component, modifier) {
    // A row of a control's fixed height: options past its width scroll into view.
    Row(
      Modifier.horizontalScroll(rememberScrollState()),
      horizontalArrangement = Arrangement.spacedBy(6.dp),
    ) {
      for (option in options) {
        val chosen = option == selected
        Box(
          Modifier.border(1.dp, if (chosen) Accent else Edge, RoundedCornerShape(12.dp))
            .background(
              if (chosen) Accent.copy(alpha = 0.12f) else Color.Transparent,
              RoundedCornerShape(12.dp),
            )
            .clickable { if (!chosen) component.send(commit, option) }
            .padding(horizontal = 10.dp, vertical = 4.dp),
        ) {
          BasicText(option)
        }
      }
    }
  }
}
