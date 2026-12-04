package ee.schimke.composeai.samples.wearsysui

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/**
 * A to-do list on the watch: one screen, the tasks. Opening it posts its notifications, a message
 * thread, a reminder with actions and a reply, and an ongoing sync.
 */
class MainActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(
      TextView(this).apply {
        text = "Tasks\n\n" + TASKS.joinToString("\n")
        textSize = 16f
        gravity = Gravity.CENTER
      },
    )
    notifications()
  }

  // Opened again (once POST_NOTIFICATIONS is granted, say), it posts them again.
  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    notifications()
  }

  private fun open(): PendingIntent =
    PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE,
    )

  private fun notifications() {
    val manager = getSystemService(NotificationManager::class.java)
    manager.createNotificationChannel(
      NotificationChannel(REMINDERS, "Reminders", NotificationManager.IMPORTANCE_DEFAULT),
    )
    manager.createNotificationChannel(
      NotificationChannel(CHAT, "Messages", NotificationManager.IMPORTANCE_DEFAULT),
    )
    val me = Person.Builder().setName("You").build()
    val sam = Person.Builder().setName("Sam Lee").build()
    manager.notify(
      1,
      Notification.Builder(this, CHAT)
        .setSmallIcon(R.drawable.ic_notify)
        .setStyle(
          Notification.MessagingStyle(me)
            .addMessage("Are we still on for the shop?", NOW - 120_000, sam)
            .addMessage("I've added milk to the list", NOW - 60_000, sam),
        )
        .setContentIntent(open())
        .setWhen(NOW - 60_000)
        .build(),
    )
    manager.notify(
      2,
      Notification.Builder(this, REMINDERS)
        .setSmallIcon(R.drawable.ic_notify)
        .setContentTitle("Pay the electricity bill")
        .setContentText("Due today, before 5pm.")
        .setStyle(
          Notification.BigTextStyle()
            .bigText("Due today. It's the last of three reminders: pay it before 5pm."),
        )
        .addAction(Notification.Action.Builder(null, "Done", open()).build())
        .addAction(Notification.Action.Builder(null, "Snooze", open()).build())
        .setContentIntent(open())
        .setWhen(NOW - 300_000)
        .build(),
    )
  }

  companion object {
    const val REMINDERS = "reminders"
    const val CHAT = "chat"
    val NOW = System.currentTimeMillis()
    val TASKS = listOf("Buy milk", "Call the bank", "Book a table", "Water the plants")
    const val DONE = 3
    const val GOAL = 7
  }
}
