package ee.schimke.composeai.systemapps.clock

import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * An alarm or timer is due: it rings as a notification on the clock's channel, which opens the
 * clock. A one-off alarm turns off once it has rung ([ClockStore.rang]).
 */
class RingReceiver : BroadcastReceiver() {

  override fun onReceive(context: Context, intent: Intent) {
    val kind = intent.getStringExtra(EXTRA_KIND) ?: return
    val id = intent.getIntExtra(EXTRA_ID, -1)
    val title = intent.getStringExtra(EXTRA_TITLE).orEmpty()
    ClockStore(context).rang(kind, id)
    ClockStore.ensureChannel(context)
    val open =
      PendingIntent.getActivity(
        context,
        id,
        Intent(context, ClockActivity::class.java),
        PendingIntent.FLAG_IMMUTABLE,
      )
    val notification =
      Notification.Builder(context, ClockStore.CHANNEL)
        .setSmallIcon(android.R.drawable.ic_lock_idle_alarm)
        .setContentTitle(if (kind == ClockStore.KIND_TIMER) "Timer" else "Alarm")
        .setContentText(
          title.ifEmpty { if (kind == ClockStore.KIND_TIMER) "Time's up" else "Alarm" },
        )
        .setCategory(Notification.CATEGORY_ALARM)
        .setContentIntent(open)
        .setAutoCancel(true)
        .build()
    context
      .getSystemService(NotificationManager::class.java)
      ?.notify(ClockStore.ringNotification(kind, id), notification)
  }

  companion object {
    const val EXTRA_KIND = "kind"
    const val EXTRA_ID = "id"
    const val EXTRA_TITLE = "title"
  }
}
