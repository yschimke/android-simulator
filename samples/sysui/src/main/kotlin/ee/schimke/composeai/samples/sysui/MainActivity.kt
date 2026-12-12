package ee.schimke.composeai.samples.sysui

import android.app.Activity
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.content.Intent
import android.content.pm.ShortcutInfo
import android.content.pm.ShortcutManager
import android.graphics.drawable.Icon
import android.os.Bundle
import android.view.Gravity
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView

/**
 * A to-do list's one screen, with a field to type a task in. Opening it posts its notifications,
 * one of each style the shade draws, and its dynamic shortcut. With `heads_up` (an intent extra) it
 * posts one urgent notification as well, which the system shows as a heads-up card; with `share`,
 * it shares the list, which opens the system's share sheet.
 */
class MainActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(48, 160, 48, 48)
        addView(
          TextView(this@MainActivity).apply {
            text = "Tasks"
            textSize = 28f
          },
        )
        addView(
          TextView(this@MainActivity).apply {
            text = TASKS.joinToString("\n") { "☐  $it" }
            textSize = 18f
            setPadding(0, 32, 0, 32)
          },
        )
        addView(EditText(this@MainActivity).apply { hint = "Add a task" })
        gravity = Gravity.TOP
      },
    )
    notifications()
    shortcuts()
    ProgressWidget.publishPreview(this)
    if (intent.getBooleanExtra("heads_up", false)) headsUp()
    if (intent.getBooleanExtra("timer", false)) Timer.post(this, paused = false)
    // Once per start: a rotation recreates the activity while its share sheet stays up.
    if (savedInstanceState == null && intent.getBooleanExtra("share", false)) share()
  }

  // Opened again (once POST_NOTIFICATIONS is granted, say), it posts them again.
  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    notifications()
    if (intent.getBooleanExtra("heads_up", false)) headsUp()
    if (intent.getBooleanExtra("timer", false)) Timer.post(this, paused = false)
    if (intent.getBooleanExtra("share", false)) share()
  }

  /** The list as text, through the system's share sheet. */
  private fun share() {
    val send =
      Intent(Intent.ACTION_SEND)
        .setType("text/plain")
        .putExtra(Intent.EXTRA_TITLE, "Tasks for today")
        .putExtra(Intent.EXTRA_TEXT, TASKS.joinToString("\n") { "• $it" })
    startActivity(Intent.createChooser(send, null))
  }

  private val manager
    get() = getSystemService(NotificationManager::class.java)

  private fun open(): PendingIntent =
    PendingIntent.getActivity(
      this,
      0,
      Intent(this, MainActivity::class.java),
      PendingIntent.FLAG_IMMUTABLE,
    )

  private fun notifications() {
    manager.createNotificationChannel(
      NotificationChannel(REMINDERS, "Reminders", NotificationManager.IMPORTANCE_DEFAULT),
    )
    manager.createNotificationChannel(
      NotificationChannel(SYNC, "Sync", NotificationManager.IMPORTANCE_LOW),
    )
    manager.createNotificationChannel(
      NotificationChannel(CHAT, "Messages", NotificationManager.IMPORTANCE_HIGH),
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
        .setContentText("Due today. It's the last of three reminders.")
        .setStyle(
          Notification.BigTextStyle()
            .bigText(
              "Due today. It's the last of three reminders: pay it before 5pm to avoid the late fee.",
            ),
        )
        .addAction(Notification.Action.Builder(null, "Done", open()).build())
        .addAction(Notification.Action.Builder(null, "Snooze", open()).build())
        .setContentIntent(open())
        .setWhen(NOW - 300_000)
        .build(),
    )
    manager.notify(
      3,
      Notification.Builder(this, SYNC)
        .setSmallIcon(R.drawable.ic_notify)
        .setContentTitle("Syncing tasks")
        .setContentText("12 of 30")
        .setProgress(30, 12, false)
        .setOngoing(true)
        .setWhen(NOW - 30_000)
        .build(),
    )
  }

  private fun headsUp() {
    manager.notify(
      4,
      Notification.Builder(this, CHAT)
        .setSmallIcon(R.drawable.ic_notify)
        .setContentTitle("Sam Lee")
        .setContentText("Running 10 minutes late, sorry!")
        .setCategory(Notification.CATEGORY_MESSAGE)
        .setContentIntent(open())
        .addAction(Notification.Action.Builder(null, "Reply", open()).build())
        .build(),
    )
  }

  private fun shortcuts() {
    getSystemService(ShortcutManager::class.java)
      .setDynamicShortcuts(
        listOf(
          ShortcutInfo.Builder(this, "today")
            .setShortLabel("Today")
            .setLongLabel("Today's tasks")
            .setIcon(Icon.createWithResource(this, R.drawable.ic_check))
            .setIntent(Intent(Intent.ACTION_VIEW, null, this, MainActivity::class.java))
            .build(),
        ),
      )
  }

  companion object {
    const val REMINDERS = "reminders"
    const val SYNC = "sync"
    const val CHAT = "chat"
    /** When the notifications are posted from: each shows as so many minutes ago. */
    val NOW = System.currentTimeMillis()
    val TASKS = listOf("Buy milk", "Call the bank", "Book a table", "Water the plants")
  }
}
