package ee.schimke.composeai.samples.wearwidgets

import android.annotation.SuppressLint
import android.content.Context
import android.util.Log
import androidx.compose.remote.creation.compose.layout.RemoteAlignment
import androidx.compose.remote.creation.compose.layout.RemoteArrangement
import androidx.compose.remote.creation.compose.layout.RemoteBox
import androidx.compose.remote.creation.compose.layout.RemoteColumn
import androidx.compose.remote.creation.compose.layout.RemoteComposable
import androidx.compose.remote.creation.compose.layout.RemoteRow
import androidx.compose.remote.creation.compose.layout.RemoteText
import androidx.compose.remote.creation.compose.layout.RemoteTime
import androidx.compose.remote.creation.compose.modifier.RemoteModifier
import androidx.compose.remote.creation.compose.modifier.background
import androidx.compose.remote.creation.compose.modifier.clip
import androidx.compose.remote.creation.compose.modifier.fillMaxSize
import androidx.compose.remote.creation.compose.modifier.fillMaxWidth
import androidx.compose.remote.creation.compose.modifier.height
import androidx.compose.remote.creation.compose.modifier.padding
import androidx.compose.remote.creation.compose.modifier.size
import androidx.compose.remote.creation.compose.shapes.RemoteCircleShape
import androidx.compose.remote.creation.compose.state.RemoteFloat
import androidx.compose.remote.creation.compose.state.clamp
import androidx.compose.remote.creation.compose.state.rc
import androidx.compose.remote.creation.compose.state.rdp
import androidx.compose.remote.creation.compose.state.rf
import androidx.compose.remote.creation.compose.state.rs
import androidx.compose.remote.creation.compose.state.rsp
import androidx.compose.remote.creation.compose.text.RemoteTextAlign
import androidx.compose.remote.creation.compose.text.RemoteTextOverflow
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.glance.wear.AssociateWithGlanceWearWidget
import androidx.glance.wear.GlanceWearWidget
import androidx.glance.wear.GlanceWearWidgetService
import androidx.glance.wear.WearWidgetData
import androidx.glance.wear.WearWidgetDocument
import androidx.glance.wear.core.WearWidgetParams
import java.time.LocalTime

private val Surface = Color(0xFF272430)
private val OnSurface = Color(0xFFE6E0E9)

/** Solid colours nothing else on the watch uses, so that a screenshot can be measured. */
private val Avatars = listOf(Color(0xFFFF0000), Color(0xFF00FF00), Color(0xFF0000FF))
private val Outside = Color(0xFFFF00FF)
private val Reported = Color(0xFF00FFFF)

/** A row is its title's 14dp line over its label's 12dp line; rows sit 4dp apart. */
private const val ROW_DP = 26f
private const val GAP_DP = 4f
private const val ROWS_DP = 3 * ROW_DP + 2 * GAP_DP

/** The Remote Compose operation that later renderers draw text with. */
private const val CORE_TEXT = 239

private const val LATE_S = 4

/** Logs the request, so that a run on a watch or an emulator records what its host sent. */
abstract class FixtureWidget : GlanceWearWidget() {
  final override suspend fun provideWidgetData(
    context: Context,
    params: WearWidgetParams,
  ): WearWidgetData {
    Log.i(
      "WidgetFixture",
      "${javaClass.simpleName} type=${params.containerType} " +
        "size=${params.widthDp}x${params.heightDp} " +
        "padding=${params.horizontalPaddingDp}x${params.verticalPaddingDp} " +
        "radius=${params.cornerRadiusDp} density=${context.resources.displayMetrics.density} " +
        "renderer=${params.rendererVersion.major}.${params.rendererVersion.minor}." +
        "${params.rendererVersion.revision} " +
        "coreText=${params.rendererVersion.supportedOperations.contains(CORE_TEXT)}",
    )
    return document(params)
  }

  abstract fun document(params: WearWidgetParams): WearWidgetData
}

/**
 * [textAlpha] fades the texts through their colour: `RemoteModifier.alpha` writes a graphics layer,
 * which the first renderers with widgets do not list, and Glance Wear throws for it.
 */
@RemoteComposable
@Composable
private fun Rows(
  lastInsetDp: Float = 0f,
  insetDp: Float = 0f,
  textAlpha: RemoteFloat? = null,
  alignment: RemoteAlignment.Vertical = RemoteAlignment.Top,
) {
  val textColor = textAlpha?.let { OnSurface.rc.copy(alpha = it) } ?: OnSurface.rc
  RemoteColumn(
    modifier = RemoteModifier.fillMaxSize().clip(),
    verticalArrangement = RemoteArrangement.spacedBy(GAP_DP.rdp, alignment),
  ) {
    for (i in 0..2) {
      RemoteRow(
        modifier =
          RemoteModifier.fillMaxWidth()
            .height(ROW_DP.rdp)
            .padding(start = (if (i == 2) lastInsetDp else insetDp).rdp),
        horizontalArrangement = RemoteArrangement.spacedBy(6.rdp),
        verticalAlignment = RemoteAlignment.CenterVertically,
      ) {
        RemoteBox(RemoteModifier.size(18.rdp).clip(RemoteCircleShape).background(Avatars[i].rc))
        RemoteColumn {
          RemoteText("Title ${i + 1}".rs, color = textColor, fontSize = 11.rsp, maxLines = 1)
          RemoteText("Room ${i + 1}".rs, color = textColor, fontSize = 9.rsp, maxLines = 1)
        }
      }
    }
  }
}

/** Three rows inside the padding the host asked for: nothing is cut. */
class Correct : FixtureWidget() {
  override fun document(params: WearWidgetParams) =
    WearWidgetDocument(background = Surface.fill()) { Rows() }
}

/**
 * The same rows in a box a little too short for them: the column that holds them cuts the last
 * label through its letters, with blank space still below it.
 */
class ClippedLabel : FixtureWidget() {
  override fun document(params: WearWidgetParams) =
    WearWidgetDocument(background = Surface.fill()) {
      RemoteBox(RemoteModifier.fillMaxWidth().height((ROWS_DP - 6f).rdp)) { Rows() }
    }
}

/** The last row starts at the container's edge, so its image crosses the rounded corner. */
class CurvedEdge : FixtureWidget() {
  override fun document(params: WearWidgetParams) =
    WearWidgetDocument(edgeToEdge = true, background = Surface.fill()) {
      RemoteBox(
        RemoteModifier.fillMaxSize().padding(vertical = (params.verticalPaddingDp / 2).rdp),
      ) {
        Rows(insetDp = params.horizontalPaddingDp, alignment = RemoteAlignment.Bottom)
      }
    }
}

/**
 * Text that appears some seconds after the document plays, late enough for a list of widgets to
 * have drawn its first frame: a settled screenshot looks right.
 */
@SuppressLint("RestrictedApi") // RemoteTime: the player's clock, which has no public form yet.
class LateText : FixtureWidget() {
  override fun document(params: WearWidgetParams): WearWidgetData {
    val now = LocalTime.now()
    val from = (now.minute * 60 + now.second + LATE_S).toFloat()
    return WearWidgetDocument(background = Surface.fill()) {
      Rows(textAlpha = clamp(RemoteTime().ContinuousSec() - from.rf, 0f.rf, 1f.rf))
    }
  }
}

/**
 * What the host reported, in cyan at its own size, on a magenta canvas. Magenta around the cyan
 * means the host draws the document larger than the size it reported.
 */
class Frame : FixtureWidget() {
  override fun document(params: WearWidgetParams) =
    WearWidgetDocument(edgeToEdge = true, background = Outside.fill()) {
      RemoteBox(RemoteModifier.fillMaxSize(), contentAlignment = RemoteAlignment.Center) {
        RemoteBox(
          RemoteModifier.size(params.widthDp.rdp, params.heightDp.rdp).background(Reported.rc),
          contentAlignment = RemoteAlignment.Center,
        ) {
          RemoteText(
            "${params.containerType}: ${params.widthDp}x${params.heightDp}".rs,
            color = Color.Black.rc,
            fontSize = 11.rsp,
          )
        }
      }
    }
}

/**
 * Aligned text, mostly in a box that wraps it: each says how it is laid out. Remote Compose players
 * before 1.0.0-alpha18, a watch's renderer among them, lay it out across the whole width and draw
 * it that far to the right of its box, which cuts it. The first line fills the width, and is safe.
 */
class CenteredText : FixtureWidget() {
  override fun document(params: WearWidgetParams) =
    WearWidgetDocument(background = Surface.fill()) {
      RemoteColumn(
        RemoteModifier.fillMaxSize(),
        verticalArrangement = RemoteArrangement.spacedBy(3.rdp),
        horizontalAlignment = RemoteAlignment.CenterHorizontally,
      ) {
        Line("Filled for width", RemoteModifier.fillMaxWidth())
        Line("Ellipsis one line")
        Line("Ellipsis two lines", maxLines = 2)
        Line("Clip one line", overflow = RemoteTextOverflow.Clip)
        Line("Ellipsis at end", align = RemoteTextAlign.End)
        Line("Ellipsis for text that is too long to fit on one line here", maxLines = 2)
      }
    }
}

@RemoteComposable
@Composable
private fun Line(
  text: String,
  modifier: RemoteModifier = RemoteModifier,
  align: RemoteTextAlign = RemoteTextAlign.Center,
  overflow: RemoteTextOverflow = RemoteTextOverflow.Ellipsis,
  maxLines: Int = 1,
) {
  RemoteText(
    text.rs,
    modifier = modifier,
    color = OnSurface.rc,
    fontSize = 9.rsp,
    textAlign = align,
    overflow = overflow,
    maxLines = maxLines,
  )
}

/**
 * How often the app has changed it, on a document asked for (or pushed) since: it is out of date
 * until the app has the widget updated, which [MainActivity] does.
 */
class Counter : FixtureWidget() {
  override fun document(params: WearWidgetParams): WearWidgetData {
    val text = "Count $count"
    return WearWidgetDocument(background = Surface.fill()) {
      RemoteBox(RemoteModifier.fillMaxSize(), contentAlignment = RemoteAlignment.Center) {
        RemoteText(text.rs, color = OnSurface.rc, fontSize = 16.rsp)
      }
    }
  }

  companion object {
    @Volatile var count = 0
  }
}

private fun Color.fill(): @RemoteComposable @Composable () -> Unit = {
  RemoteBox(RemoteModifier.fillMaxSize().background(this@fill.rc))
}

@AssociateWithGlanceWearWidget(Correct::class)
class CorrectWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = Correct()
}

@AssociateWithGlanceWearWidget(ClippedLabel::class)
class ClippedLabelWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = ClippedLabel()
}

@AssociateWithGlanceWearWidget(CurvedEdge::class)
class CurvedEdgeWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = CurvedEdge()
}

@AssociateWithGlanceWearWidget(LateText::class)
class LateTextWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = LateText()
}

@AssociateWithGlanceWearWidget(Frame::class)
class FrameWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = Frame()
}

@AssociateWithGlanceWearWidget(CenteredText::class)
class CenteredTextWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = CenteredText()
}

@AssociateWithGlanceWearWidget(Counter::class)
class CounterWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = Counter()
}
