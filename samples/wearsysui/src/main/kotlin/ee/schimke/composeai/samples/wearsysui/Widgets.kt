package ee.schimke.composeai.samples.wearsysui

import android.content.Context
import androidx.compose.remote.creation.compose.layout.RemoteAlignment
import androidx.compose.remote.creation.compose.layout.RemoteArrangement
import androidx.compose.remote.creation.compose.layout.RemoteColumn
import androidx.compose.remote.creation.compose.layout.RemoteText
import androidx.compose.remote.creation.compose.modifier.RemoteModifier
import androidx.compose.remote.creation.compose.modifier.fillMaxSize
import androidx.compose.remote.creation.compose.state.rc
import androidx.compose.remote.creation.compose.state.rs
import androidx.compose.remote.creation.compose.state.rsp
import androidx.compose.remote.creation.compose.text.RemoteFontWeight
import androidx.compose.remote.creation.compose.text.RemoteTextStyle
import androidx.glance.wear.AssociateWithGlanceWearWidget
import androidx.glance.wear.GlanceWearWidget
import androidx.glance.wear.GlanceWearWidgetService
import androidx.glance.wear.WearWidgetData
import androidx.glance.wear.WearWidgetDocument
import androidx.glance.wear.core.WearWidgetParams

private const val ON_SURFACE = 0xFFE6E0E9L
private const val ON_SURFACE_VARIANT = 0xFFCAC4D0L
private const val PRIMARY = 0xFFD0BCFFL

/** The next task, large (2×2) or small (2×1): a label over the task's name. */
@AssociateWithGlanceWearWidget(NextTask::class)
class NextTaskWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = NextTask()
}

class NextTask : GlanceWearWidget() {
  override suspend fun provideWidgetData(
    context: Context,
    params: WearWidgetParams,
  ): WearWidgetData = WearWidgetDocument {
    RemoteColumn(
      modifier = RemoteModifier.fillMaxSize(),
      verticalArrangement = RemoteArrangement.Center,
      horizontalAlignment = RemoteAlignment.CenterHorizontally,
    ) {
      // Letter spacing is one of the things only a newer renderer's core text draws.
      RemoteText(
        "Next".rs,
        color = PRIMARY.rc,
        fontSize = 13.rsp,
        style = RemoteTextStyle(letterSpacing = 2.rsp),
      )
      RemoteText(
        MainActivity.TASKS.first().rs,
        color = ON_SURFACE.rc,
        fontSize = 18.rsp,
        fontWeight = RemoteFontWeight.Bold,
        maxLines = 1,
      )
      RemoteText(
        "${MainActivity.TASKS.size} left today".rs,
        color = ON_SURFACE_VARIANT.rc,
        fontSize = 13.rsp,
      )
    }
  }
}

/** Today's progress, small (2×1): how many of the day's tasks are done. */
@AssociateWithGlanceWearWidget(Progress::class)
class ProgressWidget : GlanceWearWidgetService() {
  override val widget: GlanceWearWidget = Progress()
}

class Progress : GlanceWearWidget() {
  override suspend fun provideWidgetData(
    context: Context,
    params: WearWidgetParams,
  ): WearWidgetData = WearWidgetDocument {
    RemoteColumn(
      modifier = RemoteModifier.fillMaxSize(),
      verticalArrangement = RemoteArrangement.Center,
      horizontalAlignment = RemoteAlignment.CenterHorizontally,
    ) {
      RemoteText(
        "${MainActivity.DONE} of ${MainActivity.GOAL} done".rs,
        color = ON_SURFACE.rc,
        fontSize = 16.rsp,
        fontWeight = RemoteFontWeight.Bold,
      )
      RemoteText("Today".rs, color = ON_SURFACE_VARIANT.rc, fontSize = 13.rsp)
    }
  }
}
