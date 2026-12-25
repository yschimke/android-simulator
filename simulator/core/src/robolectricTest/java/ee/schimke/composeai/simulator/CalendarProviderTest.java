package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.provider.CalendarContract;
import android.provider.CalendarContract.Calendars;
import android.provider.CalendarContract.Events;
import android.provider.CalendarContract.Instances;
import android.provider.CalendarContract.Reminders;
import java.time.LocalDate;
import java.time.ZoneId;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class CalendarProviderTest {

  private ContentResolver resolver;

  @BeforeEach
  public void install() {
    Application app = RuntimeEnvironment.getApplication();
    CalendarProvider.install(app);
    resolver = app.getContentResolver();
  }

  /** Etar's "Add offline calendar", as a sync adapter. */
  private long addCalendar(String name) {
    ContentValues calendar = new ContentValues();
    calendar.put(Calendars.ACCOUNT_NAME, "Offline Calendar");
    calendar.put(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL);
    calendar.put(Calendars.NAME, name);
    calendar.put(Calendars.CALENDAR_DISPLAY_NAME, name);
    calendar.put(Calendars.CALENDAR_COLOR, 0xff00ff00);
    calendar.put(Calendars.CALENDAR_ACCESS_LEVEL, Calendars.CAL_ACCESS_OWNER);
    Uri uri =
        Calendars.CONTENT_URI
            .buildUpon()
            .appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
            .appendQueryParameter(Calendars.ACCOUNT_NAME, "Offline Calendar")
            .appendQueryParameter(Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL)
            .build();
    return ContentUris.parseId(resolver.insert(uri, calendar));
  }

  @Test
  public void anAppsOwnSqlSelectsCalendarsAndDefaultsMatch() {
    addCalendar("Personal");
    // EditEventFragment's calendars query; visible was never set.
    try (Cursor c =
        resolver.query(
            Calendars.CONTENT_URI,
            new String[] {Calendars._ID, Calendars.CALENDAR_DISPLAY_NAME, Calendars.OWNER_ACCOUNT},
            Calendars.CALENDAR_ACCESS_LEVEL + ">=500 AND " + Calendars.VISIBLE + "=1",
            null,
            null)) {
      assertEquals(1, c.getCount());
      c.moveToFirst();
      assertEquals("Personal", c.getString(1));
    }
  }

  @Test
  public void eventsReadWithTheirCalendarAndInstancesInTheirRange() {
    long calendar = addCalendar("Personal");
    ZoneId zone = ZoneId.systemDefault();
    long start = LocalDate.of(2026, 12, 7).atTime(9, 30).atZone(zone).toInstant().toEpochMilli();
    ContentValues event = new ContentValues();
    event.put(Events.CALENDAR_ID, calendar);
    event.put(Events.TITLE, "Dentist");
    event.put(Events.DTSTART, start);
    event.put(Events.DTEND, start + 3_600_000);
    event.put(Events.EVENT_TIMEZONE, zone.getId());
    long id = ContentUris.parseId(resolver.insert(Events.CONTENT_URI, event));
    ContentValues reminder = new ContentValues();
    reminder.put(Reminders.EVENT_ID, id);
    reminder.put(Reminders.MINUTES, 10);
    resolver.insert(Reminders.CONTENT_URI, reminder);

    try (Cursor c =
        resolver.query(
            ContentUris.withAppendedId(Events.CONTENT_URI, id),
            new String[] {
              Events.TITLE, Events.CALENDAR_DISPLAY_NAME, Events.DISPLAY_COLOR, Events.HAS_ALARM
            },
            Events.DELETED + "!=1",
            null,
            null)) {
      assertTrue(c.moveToFirst());
      assertEquals("Dentist", c.getString(0));
      assertEquals("Personal", c.getString(1));
      assertEquals(0xff00ff00, c.getInt(2));
      assertEquals(1, c.getInt(3));
    }

    // The month view's query: Julian days around the event.
    long day = LocalDate.of(2026, 12, 7).toEpochDay() + 2440588L;
    Uri byDay =
        Instances.CONTENT_BY_DAY_URI
            .buildUpon()
            .appendPath(Long.toString(day - 3))
            .appendPath(Long.toString(day + 3))
            .build();
    try (Cursor c =
        resolver.query(
            byDay,
            new String[] {
              Instances.TITLE, Instances.EVENT_ID, Instances.START_DAY, Instances.START_MINUTE
            },
            Calendars.VISIBLE + "=?",
            new String[] {"1"},
            Instances.START_DAY + "," + Instances.START_MINUTE)) {
      assertEquals(1, c.getCount());
      c.moveToFirst();
      assertEquals("Dentist", c.getString(0));
      assertEquals(id, c.getLong(1));
      assertEquals(day, c.getLong(2));
      assertEquals(9 * 60 + 30, c.getInt(3));
    }
    // An instance keeps its event's _id, and bound numeric arguments match its columns.
    Uri when =
        Instances.CONTENT_URI
            .buildUpon()
            .appendPath(Long.toString(start - 86_400_000L))
            .appendPath(Long.toString(start + 86_400_000L))
            .build();
    try (Cursor c =
        resolver.query(
            when,
            new String[] {Instances._ID, Instances.BEGIN},
            Instances.EVENT_ID + "=? AND " + Instances.BEGIN + ">=?",
            new String[] {Long.toString(id), Long.toString(start)},
            null)) {
      assertEquals(1, c.getCount());
      c.moveToFirst();
      assertEquals(id, c.getLong(0));
      assertEquals(start, c.getLong(1));
    }
    Uri later =
        Instances.CONTENT_BY_DAY_URI
            .buildUpon()
            .appendPath(Long.toString(day + 1))
            .appendPath(Long.toString(day + 9))
            .build();
    try (Cursor c = resolver.query(later, null, null, null, null)) {
      assertEquals(0, c.getCount());
    }
  }

  @Test
  public void updatesAndDeletesTakeAnId() {
    long calendar = addCalendar("Work");
    ContentValues event = new ContentValues();
    event.put(Events.CALENDAR_ID, calendar);
    event.put(Events.TITLE, "Standup");
    event.put(Events.DTSTART, 0L);
    event.put(Events.DURATION, "PT15M");
    Uri uri = resolver.insert(Events.CONTENT_URI, event);
    ContentValues rename = new ContentValues();
    rename.put(Events.TITLE, "Daily standup");
    assertEquals(1, resolver.update(uri, rename, null, null));
    try (Cursor c = resolver.query(uri, new String[] {Events.TITLE}, null, null, null)) {
      c.moveToFirst();
      assertEquals("Daily standup", c.getString(0));
    }
    assertEquals(1, resolver.delete(uri, null, null));
    try (Cursor c = resolver.query(Events.CONTENT_URI, null, null, null, null)) {
      assertEquals(0, c.getCount());
    }
    assertEquals(15 * 60_000L, CalendarProvider.durationMillis("PT15M"));
    assertEquals(3_600_000L, CalendarProvider.durationMillis("P3600S"));
    assertEquals(86_400_000L, CalendarProvider.durationMillis("P1D"));
  }
}
