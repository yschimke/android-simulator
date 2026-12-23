package ee.schimke.composeai.samples.wearwidgets

import android.annotation.SuppressLint
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.compose.remote.creation.compose.action.rememberPendingIntentAction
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
import androidx.compose.remote.creation.compose.modifier.clickable
import androidx.compose.remote.creation.compose.modifier.clip
import androidx.compose.remote.creation.compose.modifier.fillMaxHeight
import androidx.compose.remote.creation.compose.modifier.fillMaxSize
import androidx.compose.remote.creation.compose.modifier.fillMaxWidth
import androidx.compose.remote.creation.compose.modifier.height
import androidx.compose.remote.creation.compose.modifier.padding
import androidx.compose.remote.creation.compose.modifier.size
import androidx.compose.remote.creation.compose.modifier.width
import androidx.compose.remote.creation.compose.shapes.RemoteCircleShape
import androidx.compose.remote.creation.compose.state.RemoteFloat
import androidx.compose.remote.creation.compose.state.clamp
import androidx.compose.remote.creation.compose.state.rc
import androidx.compose.remote.creation.compose.state.rdp
import androidx.compose.remote.creation.compose.state.rf
import androidx.compose.remote.creation.compose.state.rs
import androidx.compose.remote.creation.compose.state.rsp
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.glance.wear.AssociateWithGlanceWearWidget
import androidx.glance.wear.GlanceWearWidget
import androidx.glance.wear.GlanceWearWidgetService
import androidx.glance.wear.WearWidgetData
import androidx.glance.wear.WearWidgetDocument
import androidx.glance.wear.core.WearWidgetParams
import java.time.LocalTime
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.launch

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
        "radius=${params.cornerRadiusDp} density=${context.resources.displayMetrics.density}",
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

/**
 * Two things to tap, each a `PendingIntent`: its text opens [MainActivity], and the arrow steps the
 * count with a broadcast to [StepReceiver], which has the widget updated.
 */
class Taps : FixtureWidget() {
  override fun document(params: WearWidgetParams): WearWidgetData {
    val text = "Taps $count"
    return WearWidgetDocument(background = Surface.fill()) {
      RemoteRow(
        modifier = RemoteModifier.fillMaxSize(),
        verticalAlignment = RemoteAlignment.CenterVertically,
      ) {
        RemoteBox(
          RemoteModifier.weight(1f.rf)
            .fillMaxHeight()
            .clickable(rememberPendingIntentAction { openPendingIntent(it) }),
          contentAlignment = RemoteAlignment.Center,
        ) {
          RemoteText(text.rs, color = OnSurface.rc, fontSize = 16.rsp)
        }
        RemoteBox(
          RemoteModifier.width(40.rdp)
            .fillMaxHeight()
            .clickable(rememberPendingIntentAction { stepPendingIntent(it) }),
          contentAlignment = RemoteAlignment.Center,
        ) {
          RemoteText(">".rs, color = OnSurface.rc, fontSize = 16.rsp)
        }
      }
    }
  }

  companion object {
    @Volatile var count = 0

    private fun openPendingIntent(context: Context) =
      PendingIntent.getActivity(
        context,
        0,
        Intent(context, MainActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE,
      )

    private fun stepPendingIntent(context: Context) =
      PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, StepReceiver::class.java),
        PendingIntent.FLAG_IMMUTABLE,
      )
  }
}

/** Steps [Taps]'s count, as a tap on its arrow asks. */
class StepReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    Taps.count++
    val pending = goAsync()
    MainScope().launch {
      try {
        Taps().triggerUpdateAll(context)
      } finally {
        pending.finish()
      }
    }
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

@AssociateWithGlanceWearWidget(Counter::class)
class CounterWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = Counter()
}

@AssociateWithGlanceWearWidget(Taps::class)
class TapsWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = Taps()
}
