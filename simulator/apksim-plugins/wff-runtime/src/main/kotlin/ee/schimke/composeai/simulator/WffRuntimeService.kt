package ee.schimke.composeai.simulator

import android.annotation.SuppressLint
import android.app.Application
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import android.view.SurfaceHolder
import androidx.wear.watchface.CanvasComplication
import androidx.wear.watchface.CanvasComplicationFactory
import androidx.wear.watchface.CanvasType
import androidx.wear.watchface.ComplicationSlot
import androidx.wear.watchface.ComplicationSlotsManager
import androidx.wear.watchface.DrawMode
import androidx.wear.watchface.RenderParameters
import androidx.wear.watchface.Renderer
import androidx.wear.watchface.WatchFace
import androidx.wear.watchface.WatchFaceRuntimeService
import androidx.wear.watchface.WatchFaceType
import androidx.wear.watchface.WatchState
import androidx.wear.watchface.complications.ComplicationSlotBounds
import androidx.wear.watchface.complications.DefaultComplicationDataSourcePolicy
import androidx.wear.watchface.complications.SystemDataSources
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.NoDataComplicationData
import androidx.wear.watchface.style.CurrentUserStyleRepository
import androidx.wear.watchface.style.UserStyleFlavors
import androidx.wear.watchface.style.UserStyleSchema
import androidx.wear.watchface.style.UserStyleSetting
import androidx.wear.watchface.style.UserStyleSetting.BooleanUserStyleSetting
import androidx.wear.watchface.style.UserStyleSetting.BooleanUserStyleSetting.BooleanOption
import androidx.wear.watchface.style.UserStyleSetting.ListUserStyleSetting
import androidx.wear.watchface.style.UserStyleSetting.ListUserStyleSetting.ListOption
import androidx.wear.watchface.style.WatchFaceLayer
import java.time.ZonedDateTime

/**
 * Draws the face of a package that has no code: the document `:simulator-dwf` compiled from its
 * XML, played by the simulator's [DwfWatchFaceClient]. What a watch asks of a face (its styles,
 * slots, always-on mode and time) comes from androidx's service.
 */
internal class WffRuntimeService : WatchFaceRuntimeService() {
  private fun entry(pkg: String): DwfWatchFaceClient.Entry =
    DwfWatchFaceClient.availableFromProperty().firstOrNull { it.id.substringBefore('/') == pkg }
      ?: error("No compiled watch face of $pkg in -D${DwfWatchFaceClient.DWF_DIR_PROPERTY}")

  @Suppress(
    "DEPRECATION",
  ) // The constructor that takes screen reader names wants string resources, which a compiled face
  // has none of.
  override fun createUserStyleSchema(resourceOnlyWatchFacePackageName: String) =
    UserStyleSchema(
      entry(resourceOnlyWatchFacePackageName).configurations.mapNotNull { spec ->
        val id = UserStyleSetting.Id(spec.id)
        val switch = spec.defaultValue.lowercase().toBooleanStrictOrNull()
        if (spec.options.isNotEmpty()) {
          val options =
            spec.options.map {
              ListOption(UserStyleSetting.Option.Id(it.id), it.displayName, it.displayName, null)
            }
          val default =
            options.firstOrNull { it.id.toString() == spec.defaultValue } ?: options.first()
          ListUserStyleSetting(
            id,
            spec.displayName,
            spec.displayName,
            null,
            options,
            WatchFaceLayer.ALL_WATCH_FACE_LAYERS,
            default,
          )
        } else if (switch != null) {
          BooleanUserStyleSetting(
            id,
            spec.displayName,
            spec.displayName,
            null,
            WatchFaceLayer.ALL_WATCH_FACE_LAYERS,
            switch,
          )
        } else null
      },
    )

  override fun createComplicationSlotsManager(
    currentUserStyleRepository: CurrentUserStyleRepository,
    resourceOnlyWatchFacePackageName: String,
  ): ComplicationSlotsManager {
    val entry = entry(resourceOnlyWatchFacePackageName)
    val factory = CanvasComplicationFactory { _, _ -> SlotData() }
    val slots =
      entry.slots
        .filter { it.hasBounds }
        .map { slot ->
          val types = slot.supportedTypes.map { ComplicationType.fromWireType(it) }.distinct()
          val width = entry.width.toFloat()
          val height = entry.height.toFloat()
          val box =
            RectF(slot.left / width, slot.top / height, slot.right / width, slot.bottom / height)
          val policy =
            SOURCES[entry.defaultProviders[slot.id]]?.let {
              DefaultComplicationDataSourcePolicy(it, types.first())
            } ?: DefaultComplicationDataSourcePolicy()
          val background = box.width() >= 1f && box.height() >= 1f
          val builder =
            if (background)
              ComplicationSlot.createBackgroundComplicationSlotBuilder(
                slot.id,
                factory,
                types,
                policy,
              )
            else
              ComplicationSlot.createRoundRectComplicationSlotBuilder(
                slot.id,
                factory,
                types,
                policy,
                ComplicationSlotBounds(box),
              )
          builder.setEnabled(slot.enabled).build()
        }
    return ComplicationSlotsManager(slots, currentUserStyleRepository)
  }

  override fun createUserStyleFlavors(
    currentUserStyleRepository: CurrentUserStyleRepository,
    complicationSlotsManager: ComplicationSlotsManager,
    resourceOnlyWatchFacePackageName: String,
  ) = UserStyleFlavors()

  override suspend fun createWatchFace(
    surfaceHolder: SurfaceHolder,
    watchState: WatchState,
    complicationSlotsManager: ComplicationSlotsManager,
    currentUserStyleRepository: CurrentUserStyleRepository,
    resourceOnlyWatchFacePackageName: String,
  ) =
    WatchFace(
      WatchFaceType.ANALOG,
      FaceRenderer(
        application,
        entry(resourceOnlyWatchFacePackageName),
        surfaceHolder,
        watchState,
        complicationSlotsManager,
        currentUserStyleRepository,
      ),
    )

  /** The document draws its slots itself, so this only keeps what the watch sent. */
  private class SlotData : CanvasComplication {
    private var data: ComplicationData = NoDataComplicationData()

    override fun getData() = data

    override fun loadData(complicationData: ComplicationData, loadDrawablesAsynchronous: Boolean) {
      data = complicationData
    }

    override fun render(
      canvas: Canvas,
      bounds: Rect,
      zonedDateTime: ZonedDateTime,
      renderParameters: RenderParameters,
      slotId: Int,
    ) {}

    override fun drawHighlight(
      canvas: Canvas,
      bounds: Rect,
      boundsType: Int,
      zonedDateTime: ZonedDateTime,
      color: Int,
    ) {}
  }

  private class FaceRenderer(
    private val app: Application,
    private val entry: DwfWatchFaceClient.Entry,
    holder: SurfaceHolder,
    private val watchState: WatchState,
    private val slots: ComplicationSlotsManager,
    private val style: CurrentUserStyleRepository,
  ) :
    Renderer.CanvasRenderer2<FaceRenderer.Assets>(
      holder,
      style,
      watchState,
      CanvasType.HARDWARE,
      FRAME_MILLIS,
      false,
    ) {
    private var client: DwfWatchFaceClient? = null
    private val sent = mutableMapOf<Int, ComplicationData>()

    private var problem: String? = null

    /** Once for as long as it stays the same: this is asked at every frame. */
    private fun report(error: String?) {
      if (error != problem) Log.e("WffRuntime", "${entry.id}: $error")
      problem = error
    }

    class Assets : SharedAssets {
      override fun onDestroy() {}
    }

    override suspend fun createSharedAssets() = Assets()

    override fun render(
      canvas: Canvas,
      bounds: Rect,
      zonedDateTime: ZonedDateTime,
      sharedAssets: Assets,
    ) {
      val ambient = renderParameters.drawMode == DrawMode.AMBIENT
      val face =
        client
          ?: DwfWatchFaceClient(app, entry) { _: DwfWatchFaceClient, _: Bitmap?, error: String? ->
              if (error != null) report(error)
            }
            .also {
              it.start(bounds.width(), bounds.height(), ambient)
              client = it
            }
      for ((setting, option) in style.userStyle.value) {
        face.setConfig(
          setting.id.toString(),
          (option as? BooleanOption)?.value?.toString() ?: option.id.toString(),
        )
      }
      send(face, ambient)
      canvas.drawColor(Color.BLACK)
      try {
        canvas.drawBitmap(
          face.renderBitmapAt(zonedDateTime.toInstant().toEpochMilli(), ambient),
          null,
          bounds,
          null,
        )
        problem = null
      } catch (
        e: IllegalStateException,) { // The player could not draw it. A black face is better than an
        // app that ends.
        report(e.message)
      }
    }

    @SuppressLint("RestrictedApi") // The player reads a complication as the watch sends it.
    private fun send(face: DwfWatchFaceClient, ambient: Boolean) {
      for ((id, slot) in slots.complicationSlots) {
        val data = slot.complicationData.value
        if (sent[id] === data || (sent[id] == null && data is NoDataComplicationData)) continue
        sent[id] = data
        val wire = data.asWireComplicationData()
        face.complication(id, wire.type, wire, ambient)
      }
    }

    override fun renderHighlightLayer(
      canvas: Canvas,
      bounds: Rect,
      zonedDateTime: ZonedDateTime,
      sharedAssets: Assets,
    ) {}

    override fun onDestroy() {
      client?.release()
      client = null
    }
  }

  private companion object {
    const val FRAME_MILLIS = 33L

    val SOURCES =
      mapOf(
        "APP_SHORTCUT" to SystemDataSources.DATA_SOURCE_APP_SHORTCUT,
        "DATE" to SystemDataSources.DATA_SOURCE_DATE,
        "DAY_AND_DATE" to SystemDataSources.DATA_SOURCE_DAY_AND_DATE,
        "DAY_OF_WEEK" to SystemDataSources.DATA_SOURCE_DAY_OF_WEEK,
        "FAVORITE_CONTACT" to SystemDataSources.DATA_SOURCE_FAVORITE_CONTACT,
        "NEXT_EVENT" to SystemDataSources.DATA_SOURCE_NEXT_EVENT,
        "STEP_COUNT" to SystemDataSources.DATA_SOURCE_STEP_COUNT,
        "SUNRISE_SUNSET" to SystemDataSources.DATA_SOURCE_SUNRISE_SUNSET,
        "TIME_AND_DATE" to SystemDataSources.DATA_SOURCE_TIME_AND_DATE,
        "UNREAD_NOTIFICATION_COUNT" to SystemDataSources.DATA_SOURCE_UNREAD_NOTIFICATION_COUNT,
        "WATCH_BATTERY" to SystemDataSources.DATA_SOURCE_WATCH_BATTERY,
        "WORLD_CLOCK" to SystemDataSources.DATA_SOURCE_WORLD_CLOCK,
      )
  }
}
