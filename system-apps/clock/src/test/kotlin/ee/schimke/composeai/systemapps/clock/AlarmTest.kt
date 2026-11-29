package ee.schimke.composeai.systemapps.clock

import java.time.DayOfWeek
import java.time.ZoneOffset
import java.time.ZonedDateTime
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** When an alarm rings next: once, repeating, snoozed, and after a dismissed occurrence. */
class AlarmTest {

  /** A Monday, 07:00 UTC. */
  private val monday7 = ZonedDateTime.of(2026, 11, 30, 7, 0, 0, 0, ZoneOffset.UTC)

  private fun alarm(days: Set<DayOfWeek> = emptySet(), skipped: Long? = null) =
    Alarm(1, 7, 30, "", days, enabled = true, skipped = skipped)

  @Test
  fun aOneOffAlarmRingsAtItsNextTimeOfDay() {
    assertEquals(monday7.withMinute(30), alarm().nextAt(monday7))
    assertEquals(monday7.withMinute(30).plusDays(1), alarm().nextAt(monday7.withHour(8)))
  }

  @Test
  fun aRepeatingAlarmRingsOnItsNextDay() {
    val weekdays = setOf(DayOfWeek.WEDNESDAY, DayOfWeek.FRIDAY)
    assertEquals(monday7.withMinute(30).plusDays(2), alarm(weekdays).nextAt(monday7))
  }

  @Test
  fun aDismissedOccurrenceOfADailyAlarmIsSkippedForTheNextDay() {
    val daily = DayOfWeek.entries.toSet()
    val dismissed = alarm(daily).upcoming(monday7)!!

    val next = alarm(daily, skipped = dismissed).nextAt(monday7)

    assertEquals(monday7.withMinute(30).plusDays(1), next)
  }

  @Test
  fun aSkipThatHasPassedNoLongerMovesTheAlarm() {
    val daily = DayOfWeek.entries.toSet()
    val yesterday = monday7.minusDays(1).withMinute(30).toInstant().toEpochMilli()

    assertEquals(monday7.withMinute(30), alarm(daily, skipped = yesterday).nextAt(monday7))
  }

  @Test
  fun aSnoozeRingsAtItsOwnTimeAndAnAlarmThatIsOffNever() {
    val at = monday7.plusMinutes(10)
    assertEquals(
      at,
      alarm()
        .copy(snoozedUntil = at.toInstant().toEpochMilli())
        .nextAt(monday7)
        ?.withZoneSameInstant(ZoneOffset.UTC),
    )
    assertNull(alarm().copy(enabled = false).nextAt(monday7))
  }
}
