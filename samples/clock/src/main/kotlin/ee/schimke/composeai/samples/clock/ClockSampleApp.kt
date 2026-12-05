package ee.schimke.composeai.samples.clock

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.time.LocalDate
import java.util.concurrent.TimeUnit

internal object ClockPrefs {
  const val ACTION_STATE_UPDATED = "ee.schimke.composeai.samples.clock.STATE_UPDATED"
  private const val PREFS = "clock_sample"
  private const val KEY_TRIAL_START = "trial_start_ms"
  private const val KEY_SYNC_COUNT = "sync_count"
  private const val KEY_ALARM_COUNT = "alarm_count"
  private const val KEY_ALARM_SCHEDULED = "alarm_scheduled"
  private val TRIAL_MS = TimeUnit.DAYS.toMillis(7)

  @Synchronized
  fun ensureTrialStarted(context: Context): Long {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    var start = prefs.getLong(KEY_TRIAL_START, -1L)
    if (start < 0L) {
      start = System.currentTimeMillis()
      prefs.edit().putLong(KEY_TRIAL_START, start).commit()
    }
    return start
  }

  fun isTrialExpired(context: Context): Boolean {
    val start = ensureTrialStarted(context)
    return (System.currentTimeMillis() - start) >= TRIAL_MS
  }

  @Synchronized
  fun syncCount(context: Context): Int =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_SYNC_COUNT, 0)

  @Synchronized
  fun incrementSyncCount(context: Context): Int {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val next = prefs.getInt(KEY_SYNC_COUNT, 0) + 1
    prefs.edit().putInt(KEY_SYNC_COUNT, next).commit()
    context.sendBroadcast(Intent(ACTION_STATE_UPDATED).setPackage(context.packageName))
    return next
  }

  @Synchronized
  fun alarmCount(context: Context): Int =
    context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getInt(KEY_ALARM_COUNT, 0)

  @Synchronized
  fun incrementAlarmCount(context: Context): Int {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    val next = prefs.getInt(KEY_ALARM_COUNT, 0) + 1
    prefs.edit().putInt(KEY_ALARM_COUNT, next).commit()
    context.sendBroadcast(Intent(ACTION_STATE_UPDATED).setPackage(context.packageName))
    return next
  }

  @Synchronized
  fun markAlarmScheduled(context: Context): Boolean {
    val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    if (prefs.getBoolean(KEY_ALARM_SCHEDULED, false)) return false
    prefs.edit().putBoolean(KEY_ALARM_SCHEDULED, true).commit()
    return true
  }
}

class DailySyncWorker(appContext: Context, params: WorkerParameters) : Worker(appContext, params) {
  override fun doWork(): Result {
    ClockPrefs.incrementSyncCount(applicationContext)
    return Result.success()
  }
}

class WeeklyAlarmReceiver : BroadcastReceiver() {
  override fun onReceive(context: Context, intent: Intent?) {
    ClockPrefs.incrementAlarmCount(context)
  }
}

class MainActivity : ComponentActivity() {
  private val refreshTick = mutableIntStateOf(0)

  private val stateReceiver =
    object : BroadcastReceiver() {
      override fun onReceive(context: Context, intent: Intent?) {
        refreshTick.intValue++
      }
    }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    ClockPrefs.ensureTrialStarted(this)

    val syncRequest =
      PeriodicWorkRequestBuilder<DailySyncWorker>(1, TimeUnit.DAYS)
        .setInitialDelay(1, TimeUnit.DAYS)
        .build()
    WorkManager.getInstance(this)
      .enqueueUniquePeriodicWork("daily-sync", ExistingPeriodicWorkPolicy.KEEP, syncRequest)

    if (ClockPrefs.markAlarmScheduled(this)) {
      val alarmManager = getSystemService(AlarmManager::class.java)
      val pendingIntent =
        PendingIntent.getBroadcast(
          this,
          1,
          Intent(this, WeeklyAlarmReceiver::class.java),
          PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
      val weekMs = TimeUnit.DAYS.toMillis(7)
      alarmManager.setRepeating(
        AlarmManager.RTC_WAKEUP,
        System.currentTimeMillis() + weekMs,
        weekMs,
        pendingIntent,
      )
    }

    val filter =
      IntentFilter().apply {
        addAction(ClockPrefs.ACTION_STATE_UPDATED)
        addAction(Intent.ACTION_TIME_CHANGED)
        addAction(Intent.ACTION_TIME_TICK)
        addAction(Intent.ACTION_TIMEZONE_CHANGED)
      }
    if (Build.VERSION.SDK_INT >= 33) {
      registerReceiver(stateReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
    } else {
      @Suppress("UnspecifiedRegisterReceiverFlag") registerReceiver(stateReceiver, filter)
    }

    setContent {
      val tick = refreshTick.intValue
      val expired = ClockPrefs.isTrialExpired(this)
      val syncs = ClockPrefs.syncCount(this)
      val alarms = ClockPrefs.alarmCount(this)
      val today = LocalDate.now().toString()
      MaterialTheme {
        Surface(modifier = Modifier.fillMaxSize()) {
          Column(
            modifier = Modifier.fillMaxSize().padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
          ) {
            Text(
              text = if (expired) "Trial expired" else "Trial active",
              style = MaterialTheme.typography.headlineMedium,
            )
            Text(text = "Sync runs: $syncs", style = MaterialTheme.typography.bodyLarge)
            Text(text = "Weekly alarms: $alarms", style = MaterialTheme.typography.bodyLarge)
            Text(text = "Date: $today (v$tick)", style = MaterialTheme.typography.bodyMedium)
          }
        }
      }
    }
  }

  override fun onDestroy() {
    unregisterReceiver(stateReceiver)
    super.onDestroy()
  }
}
