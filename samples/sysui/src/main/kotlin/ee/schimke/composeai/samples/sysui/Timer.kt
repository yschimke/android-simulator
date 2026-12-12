package ee.schimke.composeai.samples.sysui

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.widget.RemoteViews

/**
 * A timer notification with a custom view whose Pause control sends a broadcast of its own
 * (`setOnClickPendingIntent`, not a notification action). Posted only when MainActivity is started
 * with the `timer` extra, so the default screenshots do not change.
 */
object Timer {
  const val ID = 5
  private const val CHANNEL = "timers"

  fun post(context: Context, paused: Boolean) {
    val manager = context.getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
      NotificationChannel(CHANNEL, "Timers", NotificationManager.IMPORTANCE_LOW),
    )
    val views = RemoteViews(context.packageName, R.layout.timer_notification)
    views.setTextViewText(R.id.timer_label, if (paused) "Tea: paused" else "Tea: 3:00")
    views.setTextViewText(R.id.timer_pause, if (paused) "Resume" else "Pause")
    views.setOnClickPendingIntent(
      R.id.timer_pause,
      PendingIntent.getBroadcast(
        context,
        0,
        Intent(context, TimerReceiver::class.java).putExtra("paused", !paused),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
      ),
    )
    manager.notify(
      ID,
      Notification.Builder(context, CHANNEL)
        .setSmallIcon(R.drawable.ic_notify)
        .setStyle(Notification.DecoratedCustomViewStyle())
        .setCustomContentView(views)
        .setOngoing(true)
        .build(),
    )
  }
}

/** The timer's Pause / Resume control: posts the timer again, paused or running. */
class TimerReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent) {
    Timer.post(context, intent.getBooleanExtra("paused", false))
  }
}
