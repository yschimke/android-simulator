package ee.schimke.composeai.simulator;

import android.content.ContentProvider;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Context;
import android.content.pm.ProviderInfo;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteException;
import android.net.Uri;
import android.provider.BaseColumns;
import android.provider.CalendarContract;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.time.ZonedDateTime;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.robolectric.shadows.ShadowContentResolver;

/**
 * The device's {@code CalendarProvider} ({@code content://com.android.calendar/...}), in an
 * in-memory SQLite database: {@code calendars}, {@code events}, {@code reminders}, {@code
 * attendees}, {@code colors}, {@code extendedproperties}, {@code calendar_alerts} and {@code
 * instances}, queried with the app's own SQL, as on a device.
 *
 * <p>A table holds whatever columns the apps write and ask for: a column is added the first time
 * one is named, with the platform's default for the few the platform defaults ({@code deleted}
 * 0, {@code visible} 1, ...), so an app's {@code deleted!=1} or {@code visible=1} matches a row
 * that never set it. {@code events} is read, as on a device, joined with its calendar's columns
 * ({@code calendar_displayName}, {@code calendar_access_level}, {@code displayColor}); {@code
 * instances} with each event's occurrence in the range asked for, its Julian days and minutes.
 * Recurring events give their first occurrence only.
 */
public final class CalendarProvider extends ContentProvider {

  static final String AUTHORITY = CalendarContract.AUTHORITY;

  private static final Set<String> TABLES =
      Set.of(
          "calendars",
          "events",
          "reminders",
          "attendees",
          "colors",
          "extendedproperties",
          "calendar_alerts",
          "syncstate");

  /** The platform's defaults for the columns apps filter on without setting them. */
  private static final Map<String, Integer> DEFAULTS =
      Map.of(
          "deleted", 0,
          "dirty", 0,
          "visible", 1,
          "sync_events", 1,
          "hasAlarm", 0,
          "hasAttendeeData", 0,
          "allDay", 0,
          "lastSynced", 0);

  /** The columns {@code events} holds itself; the view's others are its calendar's. */
  private static final Set<String> EVENT_COLUMNS =
      constants(
          "android.provider.CalendarContract$EventsColumns",
          "android.provider.CalendarContract$SyncColumns");

  static {
    // SyncColumns' account is the calendar's: events read it through the view.
    EVENT_COLUMNS.remove(CalendarContract.Calendars.ACCOUNT_NAME);
    EVENT_COLUMNS.remove(CalendarContract.Calendars.ACCOUNT_TYPE);
  }

  private static Set<String> constants(String... interfaces) {
    Set<String> names = new HashSet<>();
    for (String name : interfaces) {
      try {
        for (java.lang.reflect.Field field : Class.forName(name).getFields()) {
          field.setAccessible(true);
          if (field.getType() == String.class) names.add((String) field.get(null));
        }
      } catch (ReflectiveOperationException e) {
        throw new IllegalStateException(e);
      }
    }
    return names;
  }

  /**
   * The platform's {@code INTEGER} columns: apps compare them with string arguments ({@code
   * visible=?} with {@code "1"}) and sort by them. The rest are {@code TEXT}, as most of the
   * platform's are, so a title of digits keeps its leading zeros.
   */
  private static final Set<String> INTEGER_COLUMNS =
      Set.of(
          "_id",
          "calendar_id",
          "event_id",
          "dtstart",
          "dtend",
          "lastDate",
          "begin",
          "end",
          "startDay",
          "endDay",
          "startMinute",
          "endMinute",
          "allDay",
          "visible",
          "sync_events",
          "deleted",
          "dirty",
          "lastSynced",
          "hasAlarm",
          "hasAttendeeData",
          "hasExtendedProperties",
          "calendar_access_level",
          "calendar_color",
          "eventColor",
          "displayColor",
          "color",
          "color_type",
          "minutes",
          "method",
          "accessLevel",
          "availability",
          "eventStatus",
          "selfAttendeeStatus",
          "attendeeRelationship",
          "attendeeType",
          "attendeeStatus",
          "guestsCanModify",
          "guestsCanInviteOthers",
          "guestsCanSeeGuests",
          "originalInstanceTime",
          "originalAllDay",
          "original_id",
          "isPrimary",
          "isOrganizer",
          "maxReminders",
          "canOrganizerRespond",
          "canModifyTimeZone",
          "canPartiallyUpdate",
          "alarmTime",
          "creationTime",
          "receivedTime",
          "notifyTime",
          "state");

  private static final Pattern MISSING_COLUMN = Pattern.compile("no such column: ([\\w.]+)");
  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  /** Julian day of 1970-01-01, as {@code Time.getJulianDay} counts. */
  private static final long EPOCH_JULIAN_DAY = 2440588L;

  private SQLiteDatabase db;

  /** Registers the provider for {@link CalendarContract#AUTHORITY}, with no calendars. */
  public static void install(Context context) {
    ProviderInfo info = new ProviderInfo();
    info.authority = AUTHORITY;
    info.packageName = "com.android.providers.calendar";
    info.name = CalendarProvider.class.getName();
    info.exported = true;
    CalendarProvider provider = new CalendarProvider();
    provider.attachInfo(context, info);
    ShadowContentResolver.registerProviderInternal(AUTHORITY, provider);
  }

  @Override
  public boolean onCreate() {
    // The database is made on the provider's first use: most apps never read a calendar, and
    // every launch would otherwise pay for SQLite's start-up before Application.onCreate().
    return true;
  }

  /** The provider's database, made with its empty tables on first use. Callers hold the lock. */
  private void open() {
    if (db != null) return;
    db = SQLiteDatabase.create(null);
    for (String table : TABLES) {
      db.execSQL("CREATE TABLE " + table + " (_id INTEGER PRIMARY KEY AUTOINCREMENT)");
    }
  }

  @Override
  public synchronized Uri insert(Uri uri, ContentValues values) {
    open();
    String table = tableOf(uri);
    if (table == null || !TABLES.contains(table)) return null;
    ContentValues row = values == null ? new ContentValues() : new ContentValues(values);
    for (String key : row.keySet()) addColumn(table, key);
    long id = db.insertOrThrow(table, null, row);
    if (table.equals("reminders") && row.containsKey(CalendarContract.Reminders.EVENT_ID)) {
      addColumn("events", CalendarContract.Events.HAS_ALARM);
      ContentValues alarm = new ContentValues();
      alarm.put(CalendarContract.Events.HAS_ALARM, 1);
      db.update(
          "events",
          alarm,
          "_id=?",
          new String[] {row.getAsString(CalendarContract.Reminders.EVENT_ID)});
    }
    changed();
    return ContentUris.withAppendedId(
        Uri.parse("content://" + AUTHORITY + "/" + table), id);
  }

  @Override
  public synchronized Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    open();
    String table = tableOf(uri);
    if (table == null) return new MatrixCursor(projection != null ? projection : new String[0]);
    long id = parseId(uri);
    String where = id >= 0 ? and(selection, "_id=" + id) : selection;
    for (int attempt = 0; ; attempt++) {
      try {
        String source = source(uri, table);
        if (source == null) {
          return new MatrixCursor(projection != null ? projection : new String[0]);
        }
        // Every column by name, not *: a cached statement keeps the columns it was prepared with
        // after a table gains one.
        String[] columns = projection != null ? projection : columns(source).toArray(new String[0]);
        Cursor cursor = db.query(source, columns, where, selectionArgs, null, null, sortOrder);
        cursor.getCount();
        return cursor;
      } catch (SQLiteException e) {
        if (attempt >= 64 || !addMissingColumn(table, e)) throw e;
      }
    }
  }

  @Override
  public String getType(Uri uri) {
    String table = tableOf(uri);
    if (table == null) return null;
    return parseId(uri) >= 0
        ? "vnd.android.cursor.item/vnd.android.calendar." + table
        : "vnd.android.cursor.dir/vnd.android.calendar." + table;
  }

  @Override
  public synchronized int update(
      Uri uri, ContentValues values, String selection, String[] selectionArgs) {
    open();
    String table = tableOf(uri);
    if (table == null || !TABLES.contains(table) || values == null) return 0;
    for (String key : values.keySet()) addColumn(table, key);
    long id = parseId(uri);
    String where = id >= 0 ? and(selection, "_id=" + id) : selection;
    for (int attempt = 0; ; attempt++) {
      try {
        int count = db.update(table, values, where, selectionArgs);
        if (count > 0) changed();
        return count;
      } catch (SQLiteException e) {
        if (attempt >= 64 || !addMissingColumn(table, e)) throw e;
      }
    }
  }

  @Override
  public synchronized int delete(Uri uri, String selection, String[] selectionArgs) {
    open();
    String table = tableOf(uri);
    if (table == null || !TABLES.contains(table)) return 0;
    long id = parseId(uri);
    String where = id >= 0 ? and(selection, "_id=" + id) : selection;
    for (int attempt = 0; ; attempt++) {
      try {
        int count = db.delete(table, where, selectionArgs);
        if (count > 0) changed();
        return count;
      } catch (SQLiteException e) {
        if (attempt >= 64 || !addMissingColumn(table, e)) throw e;
      }
    }
  }

  /**
   * Tells the observers of every calendar table, as the platform's provider does: it notifies
   * {@code content://com.android.calendar}, which on a device reaches the observers of every URI
   * under it. Robolectric's resolver tells only those of that URI and its ancestors, so each table
   * an app watches ({@code events}, Etar's views) is told itself.
   */
  private void changed() {
    Context context = getContext();
    if (context == null) return;
    List<Uri> uris = new ArrayList<>();
    uris.add(CalendarContract.CONTENT_URI);
    for (String table : List.of("calendars", "events", "instances", "reminders", "attendees")) {
      uris.add(Uri.withAppendedPath(CalendarContract.CONTENT_URI, table));
    }
    for (Uri uri : uris) context.getContentResolver().notifyChange(uri, null);
  }

  /** What a query on [uri] reads: a table, or a view built for it; null for none. */
  private String source(Uri uri, String table) {
    if (TABLES.contains(table) && !table.equals("events")) return table;
    if (table.equals("events")) return eventsView();
    if (table.equals("instances")) return instances(uri);
    return null;
  }

  /** {@code events} with its calendar's columns, as the platform's {@code view_events}. */
  private String eventsView() {
    addColumn("events", CalendarContract.Events.CALENDAR_ID);
    addColumn("events", CalendarContract.Events.EVENT_COLOR);
    addColumn("calendars", CalendarContract.Calendars.CALENDAR_COLOR);
    Set<String> eventColumns = columns("events");
    StringBuilder select = new StringBuilder("SELECT e.*");
    for (String column : columns("calendars")) {
      if (eventColumns.contains(column) || column.equals("_id")) continue;
      select.append(", c.").append(column).append(" AS ").append(column);
    }
    if (!eventColumns.contains(CalendarContract.Events.DISPLAY_COLOR)) {
      select.append(", COALESCE(e.eventColor, c.calendar_color) AS displayColor");
    }
    select.append(" FROM events e LEFT JOIN calendars c ON e.calendar_id = c._id");
    db.execSQL("DROP VIEW IF EXISTS temp.events_view");
    db.execSQL("CREATE TEMP VIEW events_view AS " + select);
    return "events_view";
  }

  /**
   * {@code instances/when/<begin>/<end>} and {@code instances/whenbyday/<startDay>/<endDay>}: the
   * events (with their calendars' columns) that overlap the range, with {@code begin}, {@code
   * end}, {@code event_id}, and the Julian days and minutes the platform adds.
   */
  private String instances(Uri uri) {
    List<String> segments = uri.getPathSegments();
    if (segments.size() < 4) return null;
    String kind = segments.get(1);
    long rangeBegin = parseLong(segments.get(2), Long.MIN_VALUE);
    long rangeEnd = parseLong(segments.get(3), Long.MAX_VALUE);
    if (kind.equals("whenbyday") || kind.equals("groupbyday")) {
      ZoneId zone = ZoneId.systemDefault();
      rangeBegin = dayStart(rangeBegin, zone);
      rangeEnd = dayStart(rangeEnd + 1, zone) - 1;
    } else if (!kind.equals("when")) {
      return null;
    }
    addColumn("events", CalendarContract.Events.DTSTART);
    addColumn("events", CalendarContract.Events.DTEND);
    addColumn("events", CalendarContract.Events.DURATION);
    addColumn("events", CalendarContract.Events.EVENT_TIMEZONE);
    addColumn("events", CalendarContract.Events.ALL_DAY);
    addColumn("events", CalendarContract.Events.DELETED);
    String view = eventsView();
    db.execSQL("DROP TABLE IF EXISTS temp.instances_view");
    db.execSQL("CREATE TEMP TABLE instances_view AS SELECT * FROM " + view + " WHERE 0");
    for (String column :
        List.of(
            CalendarContract.Instances.EVENT_ID,
            CalendarContract.Instances.BEGIN,
            CalendarContract.Instances.END,
            CalendarContract.Instances.START_DAY,
            CalendarContract.Instances.END_DAY,
            CalendarContract.Instances.START_MINUTE,
            CalendarContract.Instances.END_MINUTE)) {
      db.execSQL("ALTER TABLE temp.instances_view ADD COLUMN " + column + " INTEGER");
    }
    String[] viewColumns = columns(view).toArray(new String[0]);
    try (Cursor events =
        db.query(view, viewColumns, "deleted IS NOT 1", null, null, null, null)) {
      String[] names = events.getColumnNames();
      while (events.moveToNext()) {
        int dtStartAt = events.getColumnIndex(CalendarContract.Events.DTSTART);
        if (events.isNull(dtStartAt)) continue;
        long begin = events.getLong(dtStartAt);
        int dtEndAt = events.getColumnIndex(CalendarContract.Events.DTEND);
        long end =
            events.isNull(dtEndAt)
                ? begin + durationMillis(string(events, CalendarContract.Events.DURATION))
                : events.getLong(dtEndAt);
        if (end < rangeBegin || begin > rangeEnd) continue;
        ContentValues row = new ContentValues();
        // Each event has one instance (there is no recurrence), which keeps the event's _id.
        for (int i = 0; i < names.length; i++) {
          switch (events.getType(i)) {
            case Cursor.FIELD_TYPE_INTEGER -> row.put(names[i], events.getLong(i));
            case Cursor.FIELD_TYPE_FLOAT -> row.put(names[i], events.getDouble(i));
            case Cursor.FIELD_TYPE_STRING -> row.put(names[i], events.getString(i));
            case Cursor.FIELD_TYPE_BLOB -> row.put(names[i], events.getBlob(i));
            default -> row.putNull(names[i]);
          }
        }
        // An all-day event's times are midnight UTC; its days are those dates, wherever it is.
        boolean allDay = events.getInt(events.getColumnIndex(CalendarContract.Events.ALL_DAY)) != 0;
        ZoneId zone = allDay ? ZoneOffset.UTC : ZoneId.systemDefault();
        ZonedDateTime start = Instant.ofEpochMilli(begin).atZone(zone);
        ZonedDateTime finish = Instant.ofEpochMilli(allDay ? end - 1 : end).atZone(zone);
        row.put(CalendarContract.Instances.EVENT_ID, events.getLong(events.getColumnIndex("_id")));
        row.put(CalendarContract.Instances.BEGIN, begin);
        row.put(CalendarContract.Instances.END, end);
        row.put(
            CalendarContract.Instances.START_DAY,
            start.toLocalDate().toEpochDay() + EPOCH_JULIAN_DAY);
        row.put(
            CalendarContract.Instances.END_DAY,
            finish.toLocalDate().toEpochDay() + EPOCH_JULIAN_DAY);
        row.put(
            CalendarContract.Instances.START_MINUTE, start.getHour() * 60 + start.getMinute());
        row.put(
            CalendarContract.Instances.END_MINUTE, finish.getHour() * 60 + finish.getMinute());
        db.insertOrThrow("temp.instances_view", null, row);
      }
    }
    return "instances_view";
  }

  private static long dayStart(long julianDay, ZoneId zone) {
    if (julianDay == Long.MIN_VALUE || julianDay == Long.MAX_VALUE) return julianDay;
    return java.time.LocalDate.ofEpochDay(julianDay - EPOCH_JULIAN_DAY)
        .atStartOfDay(zone)
        .toInstant()
        .toEpochMilli();
  }

  /** An RFC 5545 duration ({@code P3600S}, {@code PT1H}, {@code P1D}, {@code P1W}), in millis. */
  static long durationMillis(String duration) {
    if (duration == null) return 0;
    Matcher m =
        Pattern.compile("([+-])?P(?:(\\d+)W)?(?:(\\d+)D)?(?:T?(?:(\\d+)H)?(?:(\\d+)M)?(?:(\\d+)S)?)?")
            .matcher(duration.trim());
    if (!m.matches()) return 0;
    long seconds =
        group(m, 2) * 7 * 86400 + group(m, 3) * 86400 + group(m, 4) * 3600 + group(m, 5) * 60
            + group(m, 6);
    return ("-".equals(m.group(1)) ? -seconds : seconds) * 1000;
  }

  private static long group(Matcher m, int group) {
    return m.group(group) == null ? 0 : Long.parseLong(m.group(group));
  }

  private static String string(Cursor cursor, String column) {
    int at = cursor.getColumnIndex(column);
    return at < 0 || cursor.isNull(at) ? null : cursor.getString(at);
  }

  /** Adds the column [e] says is missing to [table] (or, for a view, the tables behind it). */
  private boolean addMissingColumn(String table, SQLiteException e) {
    Matcher m = MISSING_COLUMN.matcher(String.valueOf(e.getMessage()));
    if (!m.find()) return false;
    String column = m.group(1);
    column = column.substring(column.lastIndexOf('.') + 1);
    String base = TABLES.contains(table) ? table : null;
    if (base == null || base.equals("events")) {
      // Read through the view: an event's own column, or else its calendar's.
      base = EVENT_COLUMNS.contains(column) ? "events" : "calendars";
    }
    if (columns(base).contains(column) || !IDENTIFIER.matcher(column).matches()) return false;
    addColumn(base, column);
    return true;
  }

  private void addColumn(String table, String column) {
    if (!IDENTIFIER.matcher(column).matches() || columns(table).contains(column)) return;
    Integer value = DEFAULTS.get(column);
    db.execSQL(
        "ALTER TABLE "
            + table
            + " ADD COLUMN "
            + column
            + (INTEGER_COLUMNS.contains(column) ? " INTEGER" : " TEXT")
            + (value == null ? "" : " DEFAULT " + value));
  }

  private Set<String> columns(String table) {
    Set<String> columns = new LinkedHashSet<>();
    try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
      while (c.moveToNext()) columns.add(c.getString(1));
    }
    return columns;
  }

  private static String and(String selection, String clause) {
    return selection == null || selection.isBlank() ? clause : "(" + selection + ") AND " + clause;
  }

  private static long parseLong(String s, long fallback) {
    try {
      return Long.parseLong(s);
    } catch (NumberFormatException e) {
      return fallback;
    }
  }

  /** Splits an SQL selection on top-level {@code AND} tokens outside single-quoted literals. */
  static List<String> splitAndClauses(String selection) {
    List<String> clauses = new ArrayList<>();
    int start = 0;
    boolean inQuotes = false;
    int len = selection.length();
    for (int i = 0; i < len; i++) {
      char c = selection.charAt(i);
      if (c == '\'') {
        if (inQuotes && i + 1 < len && selection.charAt(i + 1) == '\'') {
          i++; // SQL escaped single quote ''
        } else {
          inQuotes = !inQuotes;
        }
        continue;
      }
      if (!inQuotes
          && i > start
          && Character.isWhitespace(selection.charAt(i - 1))
          && i + 3 < len
          && selection.regionMatches(true, i, "AND", 0, 3)
          && Character.isWhitespace(selection.charAt(i + 3))) {
        clauses.add(selection.substring(start, i).trim());
        i += 3;
        start = i + 1;
      }
    }
    clauses.add(selection.substring(start).trim());
    return clauses;
  }

  private static String tableOf(Uri uri) {
    List<String> segments = uri.getPathSegments();
    return segments.isEmpty() ? null : segments.get(0);
  }

  private static long parseId(Uri uri) {
    List<String> segments = uri.getPathSegments();
    if (segments.size() != 2 || tableOf(uri).equals("instances")) return -1;
    try {
      return Long.parseLong(segments.get(1));
    } catch (NumberFormatException e) {
      return -1;
    }
  }
}
