package ee.schimke.composeai.systemapps.clock

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.provider.AlarmClock
import java.time.DayOfWeek
import java.util.Calendar

/**
 * `AlarmClock`'s intents that change the clock: `SET_ALARM`, `DISMISS_ALARM`, `SNOOZE_ALARM`,
 * `SET_TIMER` and `DISMISS_TIMER`, as a device's clock takes them. With `EXTRA_SKIP_UI` it finishes
 * at once; otherwise the clock opens on what changed. A caller asking for a result gets
 * `RESULT_OK`, or `RESULT_CANCELED` when the request names nothing to act on.
 */
class HandleApiCalls : Activity() {

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val store = ClockStore(this)
    val done =
      when (intent.action) {
        AlarmClock.ACTION_SET_ALARM -> setAlarm(store)
        AlarmClock.ACTION_DISMISS_ALARM -> dismissAlarm(store)
        AlarmClock.ACTION_SNOOZE_ALARM ->
          store.snooze(
            intent.getIntExtra(AlarmClock.EXTRA_ALARM_SNOOZE_DURATION, SNOOZE_MINUTES),
          ) != null
        AlarmClock.ACTION_SET_TIMER -> setTimer(store)
        AlarmClock.ACTION_DISMISS_TIMER ->
          store.dismissTimers { it.endsAt <= System.currentTimeMillis() } > 0
        else -> false
      }
    setResult(if (done) RESULT_OK else RESULT_CANCELED)
    if (!intent.getBooleanExtra(AlarmClock.EXTRA_SKIP_UI, false)) {
      val tab =
        if (intent.action == AlarmClock.ACTION_SET_TIMER) ClockActivity.TAB_TIMERS
        else ClockActivity.TAB_ALARMS
      startActivity(Intent(this, ClockActivity::class.java).putExtra(ClockActivity.EXTRA_TAB, tab))
    }
    finish()
  }

  /** `SET_ALARM` without a time opens the clock to set one; with one, it is set. */
  private fun setAlarm(store: ClockStore): Boolean {
    if (!intent.hasExtra(AlarmClock.EXTRA_HOUR)) return false
    val hour = intent.getIntExtra(AlarmClock.EXTRA_HOUR, 0).coerceIn(0, 23)
    val minutes = intent.getIntExtra(AlarmClock.EXTRA_MINUTES, 0).coerceIn(0, 59)
    val days =
      intent.getIntegerArrayListExtra(AlarmClock.EXTRA_DAYS).orEmpty().mapNotNull(::dayOf).toSet()
    store.setAlarm(hour, minutes, intent.getStringExtra(AlarmClock.EXTRA_MESSAGE).orEmpty(), days)
    return true
  }

  /** `DISMISS_ALARM` by `EXTRA_ALARM_SEARCH_MODE`: a time, a label, the next alarm, or all. */
  private fun dismissAlarm(store: ClockStore): Boolean {
    val mode = intent.getStringExtra(AlarmClock.EXTRA_ALARM_SEARCH_MODE)
    val now = ClockStore.now()
    val next = store.alarms().filter { it.enabled }.minByOrNull { it.nextAt(now)!!.toInstant() }
    val dismissed =
      when (mode) {
        AlarmClock.ALARM_SEARCH_MODE_ALL -> store.dismiss { true }
        AlarmClock.ALARM_SEARCH_MODE_NEXT -> store.dismiss { it.id == next?.id }
        AlarmClock.ALARM_SEARCH_MODE_LABEL -> {
          val label = intent.getStringExtra(AlarmClock.EXTRA_MESSAGE).orEmpty()
          store.dismiss { it.label.equals(label, ignoreCase = true) }
        }
        AlarmClock.ALARM_SEARCH_MODE_TIME -> {
          val hour = intent.getIntExtra(AlarmClock.EXTRA_HOUR, -1)
          val minutes = intent.getIntExtra(AlarmClock.EXTRA_MINUTES, 0)
          store.dismiss { it.hour == hour && it.minutes == minutes }
        }
        // No search mode: the alarm ringing now, else the one that rings next, as a device's
        // clock picks it.
        else -> {
          val target = store.ringing() ?: next?.id
          store.dismiss { it.id == target }
        }
      }
    return dismissed > 0
  }

  /** `SET_TIMER` without a length opens the clock to set one; with one, it starts. */
  private fun setTimer(store: ClockStore): Boolean {
    val seconds = intent.getIntExtra(AlarmClock.EXTRA_LENGTH, 0)
    if (seconds !in 1..MAX_TIMER_SECONDS) return false
    store.startTimer(seconds, intent.getStringExtra(AlarmClock.EXTRA_MESSAGE).orEmpty())
    return true
  }

  /** A `Calendar.SUNDAY`..`SATURDAY` day, as `EXTRA_DAYS` holds them. */
  private fun dayOf(calendarDay: Int): DayOfWeek? =
    when (calendarDay) {
      Calendar.MONDAY -> DayOfWeek.MONDAY
      Calendar.TUESDAY -> DayOfWeek.TUESDAY
      Calendar.WEDNESDAY -> DayOfWeek.WEDNESDAY
      Calendar.THURSDAY -> DayOfWeek.THURSDAY
      Calendar.FRIDAY -> DayOfWeek.FRIDAY
      Calendar.SATURDAY -> DayOfWeek.SATURDAY
      Calendar.SUNDAY -> DayOfWeek.SUNDAY
      else -> null
    }

  private companion object {
    const val SNOOZE_MINUTES = 10
    /** `EXTRA_LENGTH`'s documented range: 1 to 86400 seconds. */
    const val MAX_TIMER_SECONDS = 86_400
  }
}
