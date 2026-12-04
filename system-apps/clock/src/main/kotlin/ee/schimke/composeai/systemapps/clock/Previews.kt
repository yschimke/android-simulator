package ee.schimke.composeai.systemapps.clock

import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.tooling.preview.Preview
import java.time.DayOfWeek

// The clock's screens, as the simulator's phone shows them, with alarms and timers of each kind.

private const val NOW = 1_767_225_600_000L

private val ALARMS =
  listOf(
    Alarm(1, 6, 30, "Gym", setOf(DayOfWeek.MONDAY, DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY), true),
    Alarm(2, 7, 15, "", DayOfWeek.entries.take(5).toSet(), true, snoozedUntil = NOW + 300_000),
    Alarm(3, 9, 0, "Weekend", setOf(DayOfWeek.SATURDAY, DayOfWeek.SUNDAY), false),
    Alarm(4, 22, 45, "Take the bins out", emptySet(), true),
  )

private val TIMERS =
  listOf(
    Timer(1, 600, "Pasta", NOW + 423_000),
    Timer(2, 3_900, "", NOW + 3_605_000),
    Timer(3, 60, "Tea", NOW - 5_000),
  )

@Composable
private fun Screen(tab: Int, alarms: List<Alarm> = ALARMS, timers: List<Timer> = TIMERS) {
  MaterialTheme { ClockScreen(tab, alarms, timers, NOW) }
}

@Preview(name = "Alarms", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun AlarmsPreview() = Screen(ClockActivity.TAB_ALARMS)

@Preview(name = "No alarms", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun NoAlarmsPreview() = Screen(ClockActivity.TAB_ALARMS, alarms = emptyList())

@Preview(name = "Timers", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun TimersPreview() = Screen(ClockActivity.TAB_TIMERS)

@Preview(name = "No timers", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun NoTimersPreview() = Screen(ClockActivity.TAB_TIMERS, timers = emptyList())

@Preview(name = "Add alarm", showBackground = true, widthDp = 360, heightDp = 640)
@Composable
private fun AddAlarmPreview() = MaterialTheme { AddAlarm(onDone = { _, _ -> }, onCancel = {}) }
