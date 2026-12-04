package ee.schimke.composeai.samples.wearsysui

import androidx.concurrent.futures.CallbackToFutureAdapter
import androidx.wear.protolayout.ResourceBuilders
import androidx.wear.protolayout.TimelineBuilders
import androidx.wear.protolayout.material3.materialScope
import androidx.wear.protolayout.material3.primaryLayout
import androidx.wear.protolayout.material3.text
import androidx.wear.protolayout.material3.textEdgeButton
import androidx.wear.protolayout.modifiers.clickable
import androidx.wear.protolayout.types.layoutString
import androidx.wear.tiles.RequestBuilders
import androidx.wear.tiles.TileBuilders
import androidx.wear.tiles.TileService
import com.google.common.util.concurrent.ListenableFuture

/** A Material 3 tile: the next task, how many are left, and a button that opens the app. */
class TasksTile : TileService() {
  override fun onTileRequest(
    requestParams: RequestBuilders.TileRequest,
  ): ListenableFuture<TileBuilders.Tile> = CallbackToFutureAdapter.getFuture { completer ->
    val layout =
      materialScope(this, requestParams.deviceConfiguration) {
        primaryLayout(
          titleSlot = { text("Tasks".layoutString) },
          mainSlot = {
            text(
              "${MainActivity.TASKS.first()}\n${MainActivity.TASKS.size} left today".layoutString,
              maxLines = 2,
            )
          },
          bottomSlot = {
            textEdgeButton(onClick = clickable(id = "open")) { text("Open".layoutString) }
          },
        )
      }
    completer.set(
      TileBuilders.Tile.Builder()
        .setResourcesVersion(RESOURCES)
        .setTileTimeline(TimelineBuilders.Timeline.fromLayoutElement(layout))
        .build(),
    )
    "tile"
  }

  override fun onTileResourcesRequest(
    requestParams: RequestBuilders.ResourcesRequest,
  ): ListenableFuture<ResourceBuilders.Resources> = CallbackToFutureAdapter.getFuture { completer ->
    completer.set(ResourceBuilders.Resources.Builder().setVersion(RESOURCES).build())
    "resources"
  }

  private companion object {
    const val RESOURCES = "1"
  }
}
