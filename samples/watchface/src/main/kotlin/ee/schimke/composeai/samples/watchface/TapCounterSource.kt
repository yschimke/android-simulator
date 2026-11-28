package ee.schimke.composeai.samples.watchface

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.util.Log
import androidx.wear.watchface.complications.data.ComplicationData
import androidx.wear.watchface.complications.data.ComplicationType
import androidx.wear.watchface.complications.data.PlainComplicationText
import androidx.wear.watchface.complications.data.ShortTextComplicationData
import androidx.wear.watchface.complications.datasource.ComplicationDataSourceUpdateRequester
import androidx.wear.watchface.complications.datasource.ComplicationRequest
import androidx.wear.watchface.complications.datasource.SuspendingComplicationDataSourceService

/**
 * The face's complication: how many times it was tapped. Its tap action is a broadcast to
 * [TapReceiver], which counts and asks for the complication again, so a click on the desk clock
 * shows on the face. Each tap logs a `DeskClockSample: tap <n>` line.
 */
class TapCounterSource : SuspendingComplicationDataSourceService() {

  override suspend fun onComplicationRequest(request: ComplicationRequest): ComplicationData =
    data(this, taps(this))

  override fun getPreviewData(type: ComplicationType): ComplicationData? =
    if (type == ComplicationType.SHORT_TEXT) data(this, 0) else null

  companion object {
    private const val PREFS = "taps"

    fun taps(context: Context): Int =
      context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt("count", 0)

    fun increment(context: Context): Int {
      val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
      val next = prefs.getInt("count", 0) + 1
      prefs.edit().putInt("count", next).apply()
      return next
    }

    private fun data(context: Context, taps: Int): ComplicationData {
      val tap =
        PendingIntent.getBroadcast(
          context,
          0,
          Intent(context, TapReceiver::class.java),
          PendingIntent.FLAG_IMMUTABLE,
        )
      return ShortTextComplicationData.Builder(
          PlainComplicationText.Builder("$taps").build(),
          PlainComplicationText.Builder("Tapped $taps times").build(),
        )
        .setTitle(PlainComplicationText.Builder("taps").build())
        .setTapAction(tap)
        .build()
    }
  }
}

/** Counts a tap on the complication and asks the face to show the new count. */
class TapReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    val taps = TapCounterSource.increment(context)
    Log.i(DeskClockService.TAG, "tap $taps")
    ComplicationDataSourceUpdateRequester.create(
        context,
        ComponentName(context, TapCounterSource::class.java),
      )
      .requestUpdateAll()
  }
}
