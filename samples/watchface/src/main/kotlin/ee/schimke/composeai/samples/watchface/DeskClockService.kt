package ee.schimke.composeai.samples.watchface

import android.content.ComponentName
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.graphics.RectF
import android.util.Log
import android.view.SurfaceHolder
import androidx.wear.watchface.CanvasComplicationFactory
import androidx.wear.watchface.CanvasType
import androidx.wear.watchface.ComplicationSlot
import androidx.wear.watchface.ComplicationSlotsManager
import androidx.wear.watchface.DrawMode
import androidx.wear.watchface.Renderer
import androidx.wear.watchface.WatchFace
import androidx.wear.watchface.WatchFaceService
import androidx.wear.watchface.WatchFaceType
import androidx.wear.watchface.WatchState
import androidx.wear.watchface.complications.ComplicationSlotBounds
import androidx.wear.watchface.complications.DefaultComplicationDataSourcePolicy
import androidx.wear.watchface.complications.SystemDataSources
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.rendering.CanvasComplicationDrawable
import androidx.wear.watchface.complications.rendering.ComplicationDrawable
import androidx.wear.watchface.style.CurrentUserStyleRepository
import androidx.wear.watchface.style.UserStyleSchema
import java.time.ZonedDateTime
import kotlin.math.cos
import kotlin.math.min
import kotlin.math.sin

/**
 * The desk clock's sample face: hour and minute hands, a second hand that ticks once a second while
 * interactive, and in ambient the outline of the hands alone on black, redrawn once a minute. One
 * complication slot, below the centre, defaults to the APK's [TapCounterSource].
 */
class DeskClockService : WatchFaceService() {

  override fun createUserStyleSchema() = UserStyleSchema(emptyList())

  override fun createComplicationSlotsManager(
    currentUserStyleRepository: CurrentUserStyleRepository,
  ): ComplicationSlotsManager {
    val factory = CanvasComplicationFactory { watchState, listener ->
      CanvasComplicationDrawable(ComplicationDrawable(this), watchState, listener)
    }
    val slot =
      ComplicationSlot.createRoundRectComplicationSlotBuilder(
          SLOT_ID,
          factory,
          listOf(ComplicationType.SHORT_TEXT),
          DefaultComplicationDataSourcePolicy(
            ComponentName(this, TapCounterSource::class.java),
            ComplicationType.SHORT_TEXT,
            SystemDataSources.DATA_SOURCE_DAY_OF_WEEK,
            ComplicationType.SHORT_TEXT,
          ),
          ComplicationSlotBounds(RectF(0.36f, 0.62f, 0.64f, 0.82f)),
        )
        .build()
    // Two slots with no default source: the desk clock fills them with the desktop's own data
    // (the weather, the battery, the next sunrise or sunset), or whatever its menu picks.
    val left =
      ComplicationSlot.createRoundRectComplicationSlotBuilder(
          LEFT_SLOT_ID,
          factory,
          listOf(ComplicationType.RANGED_VALUE, ComplicationType.SHORT_TEXT),
          DefaultComplicationDataSourcePolicy(),
          ComplicationSlotBounds(RectF(0.16f, 0.39f, 0.38f, 0.61f)),
        )
        .build()
    val right =
      ComplicationSlot.createRoundRectComplicationSlotBuilder(
          RIGHT_SLOT_ID,
          factory,
          listOf(ComplicationType.SHORT_TEXT),
          DefaultComplicationDataSourcePolicy(),
          ComplicationSlotBounds(RectF(0.62f, 0.39f, 0.84f, 0.61f)),
        )
        .build()
    return ComplicationSlotsManager(listOf(slot, left, right), currentUserStyleRepository)
  }

  override suspend fun createWatchFace(
    surfaceHolder: SurfaceHolder,
    watchState: WatchState,
    complicationSlotsManager: ComplicationSlotsManager,
    currentUserStyleRepository: CurrentUserStyleRepository,
  ): WatchFace {
    Log.i(TAG, "createWatchFace")
    return WatchFace(
      WatchFaceType.ANALOG,
      DeskClockRenderer(
        surfaceHolder,
        watchState,
        complicationSlotsManager,
        currentUserStyleRepository,
      ),
    )
  }

  private class DeskClockRenderer(
    surfaceHolder: SurfaceHolder,
    watchState: WatchState,
    private val slots: ComplicationSlotsManager,
    repository: CurrentUserStyleRepository,
  ) :
    Renderer.CanvasRenderer2<Renderer.SharedAssets>(
      surfaceHolder,
      repository,
      watchState,
      CanvasType.SOFTWARE,
      // Once a second: the second hand ticks rather than sweeps.
      1000L,
      clearWithBackgroundTintBeforeRenderingHighlightLayer = false,
    ) {

    private val dial = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF10151C.toInt() }
    private val ring =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        color = ACCENT
      }
    private val hand =
      Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeCap = Paint.Cap.ROUND
        color = Color.WHITE
      }
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB0BEC5.toInt() }

    override suspend fun createSharedAssets() =
      object : Renderer.SharedAssets {
        override fun onDestroy() = Unit
      }

    override fun render(
      canvas: Canvas,
      bounds: Rect,
      zonedDateTime: ZonedDateTime,
      sharedAssets: Renderer.SharedAssets,
    ) {
      val ambient = renderParameters.drawMode == DrawMode.AMBIENT
      val cx = bounds.exactCenterX()
      val cy = bounds.exactCenterY()
      val r = min(bounds.width(), bounds.height()) / 2f
      canvas.drawColor(Color.BLACK)
      if (!ambient) {
        canvas.drawCircle(cx, cy, r, dial)
        ring.strokeWidth = r * 0.03f
        canvas.drawCircle(cx, cy, r * 0.96f, ring)
        for (i in 0 until 12) {
          val a = Math.toRadians(i * 30.0)
          tick.strokeWidth = r * if (i % 3 == 0) 0.035f else 0.018f
          canvas.drawLine(
            cx + (r * 0.80f * sin(a)).toFloat(),
            cy - (r * 0.80f * cos(a)).toFloat(),
            cx + (r * 0.90f * sin(a)).toFloat(),
            cy - (r * 0.90f * cos(a)).toFloat(),
            tick,
          )
        }
        for ((_, slot) in slots.complicationSlots) {
          if (slot.enabled) slot.render(canvas, zonedDateTime, renderParameters)
        }
      }
      val minutes = zonedDateTime.minute + zonedDateTime.second / 60f
      val hours = zonedDateTime.hour % 12 + minutes / 60f
      hand.style = if (ambient) Paint.Style.STROKE else Paint.Style.FILL_AND_STROKE
      hand.color = Color.WHITE
      drawHand(canvas, cx, cy, hours * 30f, r * 0.50f, r * 0.06f)
      drawHand(canvas, cx, cy, minutes * 6f, r * 0.75f, r * 0.04f)
      if (!ambient) {
        hand.color = ACCENT
        drawHand(canvas, cx, cy, zonedDateTime.second * 6f, r * 0.85f, r * 0.015f)
        canvas.drawCircle(cx, cy, r * 0.03f, hand)
      }
    }

    private fun drawHand(
      canvas: Canvas,
      cx: Float,
      cy: Float,
      degrees: Float,
      length: Float,
      width: Float,
    ) {
      val a = Math.toRadians(degrees.toDouble())
      hand.strokeWidth = width
      canvas.drawLine(
        cx,
        cy,
        cx + (length * sin(a)).toFloat(),
        cy - (length * cos(a)).toFloat(),
        hand,
      )
    }

    override fun renderHighlightLayer(
      canvas: Canvas,
      bounds: Rect,
      zonedDateTime: ZonedDateTime,
      sharedAssets: Renderer.SharedAssets,
    ) {
      for ((_, slot) in slots.complicationSlots) {
        if (slot.enabled) slot.renderHighlightLayer(canvas, zonedDateTime, renderParameters)
      }
    }
  }

  companion object {
    const val TAG = "DeskClockSample"
    const val SLOT_ID = 1
    const val LEFT_SLOT_ID = 2
    const val RIGHT_SLOT_ID = 3
    private const val ACCENT = 0xFFFFB300.toInt()
  }
}
