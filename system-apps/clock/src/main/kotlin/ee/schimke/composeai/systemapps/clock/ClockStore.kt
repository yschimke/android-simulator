package ee.schimke.composeai.systemapps.clock

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.os.Build
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import org.json.JSONArray
import org.json.JSONObject

/** An alarm: a time of day, the days it repeats on (none: once), and a label. */
data class Alarm(
  val id: Int,
  val hour: Int,
  val minutes: Int,
  val label: String,
  val days: Set<DayOfWeek>,
  val enabled: Boolean,
  /** When a snooze rings it again, in epoch millis; null when it is not snoozed. */
  val snoozedUntil: Long? = null,
  /**
   * A repeating alarm's occurrence that was dismissed before it rang, in epoch millis: it rings
   * next on the day after. Null when none was.
   */
  val skipped: Long? = null,
) {
  /** `07:30`. */
  val time: String
    get() = "%02d:%02d".format(hour, minutes)

  /** [nextAt] in epoch millis. */
  fun upcoming(now: ZonedDateTime): Long? = nextAt(now)?.toInstant()?.toEpochMilli()

  /** When it next rings after [now], or null when it is off. */
  fun nextAt(now: ZonedDateTime): ZonedDateTime? {
    if (!enabled) return null
    snoozedUntil?.let {
      return Instant.ofEpochMilli(it).atZone(now.zone)
    }
    // After a dismissed occurrence, the search starts from it, so the next one is a later day.
    val from =
      skipped?.let { Instant.ofEpochMilli(it).atZone(now.zone) }?.takeIf { it.isAfter(now) } ?: now
    var at = from.with(LocalTime.of(hour, minutes)).withSecond(0).withNano(0)
    if (!at.isAfter(from)) at = at.plusDays(1)
    if (days.isNotEmpty()) while (at.dayOfWeek !in days) at = at.plusDays(1)
    return at
  }
}

/** A timer: how long it was set for, its label, and when it is due (epoch millis). */
data class Timer(val id: Int, val lengthSeconds: Int, val label: String, val endsAt: Long)

/**
 * The clock's alarms and timers, kept in the app's preferences, and each one's ring scheduled with
 * `AlarmManager`: an alarm as an alarm clock (`setAlarmClock`, which `getNextAlarmClock` reports),
 * a timer as an exact alarm. [RingReceiver] rings them.
 */
class ClockStore(context: Context) {

  /**
   * The application's context: an alarm outlives the activity or receiver that set it, as it does
   * with the device's one `AlarmManager`.
   */
  private val context: Context = context.applicationContext

  private val preferences: SharedPreferences =
    this.context.getSharedPreferences(PREFERENCES, Context.MODE_PRIVATE)
  private val alarmManager = this.context.getSystemService(AlarmManager::class.java)

  /** Calls [listener] after every change, until [stop] is called with the returned handle. */
  fun watch(listener: () -> Unit): SharedPreferences.OnSharedPreferenceChangeListener {
    val wrapped = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> listener() }
    preferences.registerOnSharedPreferenceChangeListener(wrapped)
    return wrapped
  }

  /** Stops a [watch]. */
  fun stop(handle: SharedPreferences.OnSharedPreferenceChangeListener) {
    preferences.unregisterOnSharedPreferenceChangeListener(handle)
  }

  fun alarms(): List<Alarm> =
    array(ALARMS).map { o ->
      Alarm(
        id = o.getInt("id"),
        hour = o.getInt("hour"),
        minutes = o.getInt("minutes"),
        label = o.optString("label"),
        days = o.optJSONArray("days").ints().map(DayOfWeek::of).toSet(),
        enabled = o.optBoolean("enabled", true),
        snoozedUntil = if (o.has("snoozedUntil")) o.getLong("snoozedUntil") else null,
        skipped = if (o.has("skipped")) o.getLong("skipped") else null,
      )
    }

  fun timers(): List<Timer> =
    array(TIMERS).map { o ->
      Timer(o.getInt("id"), o.getInt("lengthSeconds"), o.optString("label"), o.getLong("endsAt"))
    }

  /** Adds an alarm, or turns on the one already set for that time and label; returns it. */
  fun setAlarm(hour: Int, minutes: Int, label: String, days: Set<DayOfWeek>): Alarm {
    val existing =
      alarms().firstOrNull { it.hour == hour && it.minutes == minutes && it.label == label }
    val alarm =
      existing?.copy(enabled = true, days = days, snoozedUntil = null, skipped = null)
        ?: Alarm(nextId(), hour, minutes, label, days, enabled = true)
    saveAlarms(alarms().filter { it.id != alarm.id } + alarm)
    return alarm
  }

  /** Turns [alarm] on or off. */
  fun setEnabled(alarm: Alarm, enabled: Boolean) {
    saveAlarms(
      alarms().map {
        if (it.id == alarm.id) it.copy(enabled = enabled, snoozedUntil = null, skipped = null)
        else it
      },
    )
  }

  /** Deletes [alarm]. */
  fun delete(alarm: Alarm) {
    cancel(ringIntent(KIND_ALARM, alarm.id))
    saveAlarms(alarms().filter { it.id != alarm.id })
  }

  /**
   * Dismisses alarms, as `ACTION_DISMISS_ALARM` asks: a one-off alarm turns off, a repeating one
   * skips to its next day. Returns how many it dismissed.
   */
  fun dismiss(now: ZonedDateTime = now(), matching: (Alarm) -> Boolean): Int {
    val ringing = preferences.getInt(RINGING, NONE)
    // The alarm ringing now is a candidate too: a one-off one is off by the time it rings.
    val hits = alarms().filter { (it.enabled || it.id == ringing) && matching(it) }
    if (hits.any { it.id == ringing }) {
      preferences.edit().remove(RINGING).commit()
      clearRing(context, KIND_ALARM, ringing)
    }
    saveAlarms(
      alarms().map { alarm ->
        if (alarm !in hits) alarm
        else if (alarm.days.isEmpty()) alarm.copy(enabled = false, snoozedUntil = null)
        // The one ringing is done with; a repeating one dismissed ahead skips its next occurrence.
        else if (alarm.id == ringing) alarm.copy(snoozedUntil = null)
        else
          alarm.copy(snoozedUntil = null, skipped = alarm.copy(snoozedUntil = null).upcoming(now))
      },
    )
    return hits.size
  }

  /** The id of the alarm ringing now (rung, and neither dismissed nor snoozed), or null. */
  fun ringing(): Int? =
    preferences.getInt(RINGING, NONE).takeIf { id -> alarms().any { it.id == id } }

  /**
   * Snoozes for [minutes] the alarm ringing now, as `ACTION_SNOOZE_ALARM` does on a device, else
   * the one that rings next; returns it, or null when there is neither. A one-off alarm that rang
   * is off by then, and a snooze turns it on again until it has rung once more.
   */
  fun snooze(minutes: Int, now: ZonedDateTime = now()): Alarm? {
    val ringing =
      preferences.getInt(RINGING, NONE).let { id -> alarms().firstOrNull { it.id == id } }
    val target =
      ringing
        ?: alarms().filter { it.enabled }.minByOrNull { it.nextAt(now)!!.toInstant() }
        ?: return null
    val until = now.plusMinutes(minutes.toLong()).toInstant().toEpochMilli()
    preferences.edit().remove(RINGING).commit()
    saveAlarms(
      alarms().map {
        if (it.id == target.id) it.copy(enabled = true, snoozedUntil = until) else it
      },
    )
    return target
  }

  /** Starts a timer of [seconds]; returns it. */
  fun startTimer(seconds: Int, label: String, now: Long = System.currentTimeMillis()): Timer {
    val timer = Timer(nextId(), seconds, label, now + seconds * 1000L)
    saveTimers(timers() + timer)
    return timer
  }

  /** Removes timers, as `ACTION_DISMISS_TIMER` does with those that have rung; returns how many. */
  fun dismissTimers(matching: (Timer) -> Boolean): Int {
    val hits = timers().filter(matching)
    hits.forEach {
      cancel(ringIntent(KIND_TIMER, it.id))
      clearRing(context, KIND_TIMER, it.id)
    }
    saveTimers(timers() - hits.toSet())
    return hits.size
  }

  /** The alarm or timer [id] has rung: a one-off alarm turns off, a snooze is spent. */
  fun rang(kind: String, id: Int) {
    if (kind == KIND_TIMER) return
    // The alarm ringing now, for a snooze to find after it has turned off.
    preferences.edit().putInt(RINGING, id).commit()
    saveAlarms(
      alarms().map {
        if (it.id != id) it
        // A one-off alarm is done once it has rung, snoozed or not; a repeating one rings on.
        else if (it.days.isEmpty()) it.copy(enabled = false, snoozedUntil = null)
        else it.copy(snoozedUntil = null)
      },
    )
  }

  private fun saveAlarms(alarms: List<Alarm>) {
    val json = JSONArray()
    for (alarm in alarms.sortedWith(compareBy({ it.hour }, { it.minutes }, { it.id }))) {
      json.put(
        JSONObject()
          .put("id", alarm.id)
          .put("hour", alarm.hour)
          .put("minutes", alarm.minutes)
          .put("label", alarm.label)
          .put("days", JSONArray(alarm.days.map { it.value }.sorted()))
          .put("enabled", alarm.enabled)
          .apply { alarm.snoozedUntil?.let { put("snoozedUntil", it) } }
          .apply { alarm.skipped?.let { put("skipped", it) } },
      )
    }
    preferences.edit().putString(ALARMS, json.toString()).commit()
    schedule(alarms)
  }

  private fun saveTimers(timers: List<Timer>) {
    val json = JSONArray()
    for (timer in timers) {
      json.put(
        JSONObject()
          .put("id", timer.id)
          .put("lengthSeconds", timer.lengthSeconds)
          .put("label", timer.label)
          .put("endsAt", timer.endsAt),
      )
      // A timer that has rung stays listed until dismissed, and is not scheduled again.
      if (timer.endsAt > System.currentTimeMillis()) {
        ring(timer.endsAt, ringIntent(KIND_TIMER, timer.id, timer.label), clock = false)
      }
    }
    preferences.edit().putString(TIMERS, json.toString()).commit()
  }

  /** Each alarm's next ring, scheduled; one that is off has none. */
  private fun schedule(alarms: List<Alarm>) {
    val now = now()
    for (alarm in alarms) {
      val intent = ringIntent(KIND_ALARM, alarm.id, alarm.label.ifEmpty { alarm.time })
      val at = alarm.nextAt(now)
      if (at == null) cancel(intent) else ring(at.toInstant().toEpochMilli(), intent, clock = true)
    }
  }

  private fun ring(at: Long, operation: PendingIntent, clock: Boolean) {
    val manager = alarmManager ?: return
    if (clock) {
      val show =
        PendingIntent.getActivity(
          context,
          0,
          Intent(context, ClockActivity::class.java),
          PendingIntent.FLAG_IMMUTABLE,
        )
      manager.setAlarmClock(AlarmManager.AlarmClockInfo(at, show), operation)
    } else if (Build.VERSION.SDK_INT < 31 || manager.canScheduleExactAlarms()) {
      manager.setExactAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
    } else {
      manager.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, operation)
    }
  }

  private fun cancel(operation: PendingIntent) {
    alarmManager?.cancel(operation)
  }

  private fun ringIntent(kind: String, id: Int, title: String = ""): PendingIntent =
    PendingIntent.getBroadcast(
      context,
      (if (kind == KIND_TIMER) TIMER_CODES else 0) + id,
      Intent(context, RingReceiver::class.java)
        .putExtra(RingReceiver.EXTRA_KIND, kind)
        .putExtra(RingReceiver.EXTRA_ID, id)
        .putExtra(RingReceiver.EXTRA_TITLE, title),
      PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
    )

  private fun nextId(): Int {
    val id = preferences.getInt(NEXT_ID, 1)
    preferences.edit().putInt(NEXT_ID, id + 1).commit()
    return id
  }

  private fun array(key: String): List<JSONObject> {
    val json = JSONArray(preferences.getString(key, "[]"))
    return (0 until json.length()).map { json.getJSONObject(it) }
  }

  private fun JSONArray?.ints(): List<Int> =
    if (this == null) emptyList() else (0 until length()).map { getInt(it) }

  companion object {
    const val KIND_ALARM = "alarm"
    const val KIND_TIMER = "timer"
    const val CHANNEL = "alarms"
    private const val PREFERENCES = "clock"
    private const val ALARMS = "alarms"
    private const val TIMERS = "timers"
    private const val NEXT_ID = "nextId"
    private const val RINGING = "ringing"
    private const val NONE = -1
    private const val TIMER_CODES = 1_000_000

    fun now(): ZonedDateTime = ZonedDateTime.now(ZoneId.systemDefault())

    /** The notification an alarm or timer rings with ([RingReceiver]). */
    fun ringNotification(kind: String, id: Int): Int = kind.hashCode() + id

    /** Takes down the notification [kind] [id] rang with, once it is dismissed. */
    fun clearRing(context: Context, kind: String, id: Int) {
      context.getSystemService(NotificationManager::class.java)?.cancel(ringNotification(kind, id))
    }

    /** The channel the clock rings on. */
    fun ensureChannel(context: Context) {
      val manager = context.getSystemService(NotificationManager::class.java) ?: return
      if (manager.getNotificationChannel(CHANNEL) != null) return
      manager.createNotificationChannel(
        NotificationChannel(CHANNEL, "Alarms and timers", NotificationManager.IMPORTANCE_HIGH),
      )
    }
  }
}
