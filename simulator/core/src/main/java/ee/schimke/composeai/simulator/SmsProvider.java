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
import android.os.ParcelFileDescriptor;
import android.provider.Telephony;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.TreeSet;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.robolectric.shadows.ShadowContentResolver;

/**
 * The device's telephony provider ({@code content://sms}, {@code content://mms} and {@code
 * content://mms-sms}), in an in-memory SQLite database: text messages, multimedia messages with
 * their parts and addresses, and the conversations ({@code threads}) and canonical addresses
 * they belong to, queried with the app's own SQL, as on a device.
 *
 * <p>A message gets its conversation from its address when it names none, the box it was
 * inserted into ({@code content://sms/sent} is {@code type} 2), and the time it was inserted;
 * each change updates its conversation's date, snippet, count and read state, as the platform's
 * triggers do. {@code content://mms-sms/threadID?recipient=...} finds or makes the conversation of
 * a set of recipients ({@code Telephony.Threads.getOrCreateThreadId}). A table gains a column the
 * first time an app names one it lacks.
 */
public final class SmsProvider extends ContentProvider {

  static final String SMS = "sms";
  static final String MMS = "mms";
  static final String MMS_SMS = "mms-sms";

  /** The tables and their declared columns; INTEGER ones compare with string arguments. */
  private static final Map<String, String> SCHEMA =
      Map.of(
          "sms",
          "thread_id INTEGER, address TEXT, person INTEGER, date INTEGER, date_sent INTEGER"
              + " DEFAULT 0, protocol INTEGER, read INTEGER DEFAULT 0, status INTEGER DEFAULT -1,"
              + " type INTEGER, reply_path_present INTEGER, subject TEXT, body TEXT,"
              + " service_center TEXT, locked INTEGER DEFAULT 0, sub_id INTEGER DEFAULT -1,"
              + " error_code INTEGER DEFAULT 0, creator TEXT, seen INTEGER DEFAULT 0",
          "pdu",
          "thread_id INTEGER, date INTEGER, date_sent INTEGER DEFAULT 0, msg_box INTEGER, read"
              + " INTEGER DEFAULT 0, m_id TEXT, sub TEXT, sub_cs INTEGER, ct_t TEXT, ct_l TEXT,"
              + " exp INTEGER, m_cls TEXT, m_type INTEGER, v INTEGER, m_size INTEGER, pri INTEGER,"
              + " rr INTEGER, rpt_a INTEGER, resp_st INTEGER, st INTEGER, tr_id TEXT, retr_st"
              + " INTEGER, retr_txt TEXT, retr_txt_cs INTEGER, read_status INTEGER, ct_cls INTEGER,"
              + " resp_txt TEXT, d_tm INTEGER, d_rpt INTEGER, locked INTEGER DEFAULT 0, sub_id"
              + " INTEGER DEFAULT -1, seen INTEGER DEFAULT 0, creator TEXT, text_only INTEGER"
              + " DEFAULT 0",
          "part",
          "mid INTEGER, seq INTEGER DEFAULT 0, ct TEXT, name TEXT, chset INTEGER, cd TEXT, fn"
              + " TEXT, cid TEXT, cl TEXT, ctt_s INTEGER, ctt_t TEXT, _data TEXT, text TEXT",
          "addr",
          "msg_id INTEGER, contact_id INTEGER, address TEXT, type INTEGER, charset INTEGER",
          "threads",
          "date INTEGER DEFAULT 0, message_count INTEGER DEFAULT 0, recipient_ids TEXT, snippet"
              + " TEXT, snippet_cs INTEGER DEFAULT 0, read INTEGER DEFAULT 1, archived INTEGER"
              + " DEFAULT 0, type INTEGER DEFAULT 0, error INTEGER DEFAULT 0, has_attachment"
              + " INTEGER DEFAULT 0",
          "canonical_addresses",
          "address TEXT");

  /** {@code content://sms/<box>}'s {@code type}, and {@code content://mms/<box>}'s {@code msg_box}. */
  private static final Map<String, Integer> SMS_BOXES =
      Map.of("inbox", 1, "sent", 2, "draft", 3, "outbox", 4, "failed", 5, "queued", 6);

  private static final Map<String, Integer> MMS_BOXES =
      Map.of("inbox", 1, "sent", 2, "drafts", 3, "outbox", 4);

  private static final Pattern MISSING_COLUMN = Pattern.compile("no such column: ([\\w.]+)");
  private static final Pattern IDENTIFIER = Pattern.compile("[A-Za-z_][A-Za-z0-9_]*");

  private SQLiteDatabase db;

  /** Registers the provider for {@code sms}, {@code mms} and {@code mms-sms}, with no messages. */
  public static void install(Context context) {
    ProviderInfo info = new ProviderInfo();
    info.authority = SMS + ";" + MMS + ";" + MMS_SMS;
    info.packageName = "com.android.providers.telephony";
    info.name = SmsProvider.class.getName();
    info.exported = true;
    SmsProvider provider = new SmsProvider();
    provider.attachInfo(context, info);
    for (String authority : List.of(SMS, MMS, MMS_SMS)) {
      ShadowContentResolver.registerProviderInternal(authority, provider);
    }
  }

  @Override
  public boolean onCreate() {
    db = SQLiteDatabase.create(null);
    for (Map.Entry<String, String> table : SCHEMA.entrySet()) {
      db.execSQL(
          "CREATE TABLE "
              + table.getKey()
              + " (_id INTEGER PRIMARY KEY AUTOINCREMENT, "
              + table.getValue()
              + ")");
    }
    return true;
  }

  /** Where a URI points: a table, a row's id or -1, and the rows it covers. */
  private record Target(String table, long id, String where) {}

  /** [uri]'s table and rows, or null for one this provider has none of. */
  private Target target(Uri uri) {
    String authority = uri.getAuthority();
    List<String> path = uri.getPathSegments();
    String first = path.isEmpty() ? null : path.get(0);
    String second = path.size() > 1 ? path.get(1) : null;
    if (SMS.equals(authority)) {
      if (first == null) return new Target("sms", -1, null);
      if (isId(first)) return new Target("sms", Long.parseLong(first), null);
      if (first.equals("conversations")) {
        return second != null && isId(second)
            ? new Target("sms", -1, "thread_id=" + second)
            : new Target("threads", -1, null);
      }
      Integer box = SMS_BOXES.get(first);
      if (box == null) return null;
      if (second != null && isId(second)) return new Target("sms", Long.parseLong(second), null);
      return new Target("sms", -1, "type=" + box);
    }
    if (MMS.equals(authority)) {
      if (first == null) return new Target("pdu", -1, null);
      if (first.equals("part")) {
        return second != null && isId(second)
            ? new Target("part", Long.parseLong(second), null)
            : new Target("part", -1, null);
      }
      if (isId(first)) {
        if ("part".equals(second)) return new Target("part", -1, "mid=" + first);
        if ("addr".equals(second)) return new Target("addr", -1, "msg_id=" + first);
        return new Target("pdu", Long.parseLong(first), null);
      }
      Integer box = MMS_BOXES.get(first);
      if (box == null) return null;
      if (second != null && isId(second)) return new Target("pdu", Long.parseLong(second), null);
      return new Target("pdu", -1, "msg_box=" + box);
    }
    if (MMS_SMS.equals(authority)) {
      if ("conversations".equals(first)) {
        return second != null && isId(second)
            ? new Target("sms", -1, "thread_id=" + second)
            : new Target("threads", -1, null);
      }
      if ("canonical-addresses".equals(first)) return new Target("canonical_addresses", -1, null);
      if ("canonical-address".equals(first) && second != null && isId(second)) {
        return new Target("canonical_addresses", Long.parseLong(second), null);
      }
    }
    return null;
  }

  private static boolean isId(String segment) {
    if (segment.isEmpty()) return false;
    for (int i = 0; i < segment.length(); i++) {
      if (!Character.isDigit(segment.charAt(i))) return false;
    }
    return true;
  }

  @Override
  public synchronized Cursor query(
      Uri uri, String[] projection, String selection, String[] selectionArgs, String sortOrder) {
    if (MMS_SMS.equals(uri.getAuthority())
        && uri.getPathSegments().size() == 1
        && "threadID".equals(uri.getPathSegments().get(0))) {
      MatrixCursor cursor = new MatrixCursor(new String[] {Telephony.Threads._ID});
      cursor.addRow(new Object[] {threadId(uri.getQueryParameters("recipient"))});
      return cursor;
    }
    Target target = target(uri);
    if (target == null) {
      return new MatrixCursor(projection != null ? projection : new String[] {"_id"});
    }
    boolean isCombined = combined(uri);
    String otpExclusion = otpExclusionClause(target.table(), isCombined);
    String where = and(and(and(selection, target.where()), idClause(target)), otpExclusion);
    for (int attempt = 0; ; attempt++) {
      try {
        String source =
            target.table().equals("threads")
                ? conversations()
                : isCombined ? messages() : target.table();
        String[] columns = projection != null ? projection : columns(source).toArray(new String[0]);
        Cursor cursor = db.query(source, columns, where, selectionArgs, null, null, sortOrder);
        cursor.getCount();
        return cursor;
      } catch (SQLiteException e) {
        if (attempt >= 64 || !addMissingColumn(target.table(), e)) throw e;
      }
    }
  }

  /**
   * Android 17 (API 37+): hides OTP inbox messages younger than 3 hours from apps that are not the
   * default SMS app.
   */
  private String otpExclusionClause(String table, boolean isCombined) {
    if (android.os.Build.VERSION.SDK_INT < 37) return null;
    if (!"sms".equals(table) && !isCombined) return null;
    Context context = getContext();
    if (context == null) return null;
    String own = context.getPackageName();
    if (own != null && own.equals(Telephony.Sms.getDefaultSmsPackage(context))) return null;
    int targetSdk =
        context.getApplicationContext() instanceof android.app.Application
            ? Permissions.targetSdk((android.app.Application) context.getApplicationContext())
            : context.getApplicationInfo().targetSdkVersion;
    long cutoff = SimulatorClock.nowMillis() - SmsMessages.OTP_DELAY_MS;
    List<Long> hidden = new ArrayList<>();
    try (Cursor c =
        db.rawQuery(
            "SELECT _id, body FROM sms WHERE type=1 AND date > ?",
            new String[] {Long.toString(cutoff)})) {
      while (c.moveToNext()) {
        String body = c.getString(1);
        if (SmsMessages.isOtpDelayedForApp(body, android.os.Build.VERSION.SDK_INT, targetSdk, false)) {
          hidden.add(c.getLong(0));
        }
      }
    }
    if (hidden.isEmpty()) return null;
    StringBuilder ids = new StringBuilder();
    for (int i = 0; i < hidden.size(); i++) {
      if (i > 0) ids.append(',');
      ids.append(hidden.get(i));
    }
    return isCombined
        ? "NOT (transport_type='sms' AND _id IN (" + ids + "))"
        : "_id NOT IN (" + ids + ")";
  }

  /** Whether [uri] is a conversation's messages of both kinds: {@code mms-sms/conversations/<id>}. */
  private static boolean combined(Uri uri) {
    List<String> path = uri.getPathSegments();
    return MMS_SMS.equals(uri.getAuthority())
        && path.size() == 2
        && "conversations".equals(path.get(0))
        && isId(path.get(1));
  }

  /**
   * Text and multimedia messages together, as the platform's {@code mms-sms} provider gives a
   * conversation's: each with its {@code transport_type} ({@code sms} or {@code mms}) and a {@code
   * normalized_date} in milliseconds (a multimedia message's {@code date} is in seconds), and the
   * other kind's columns null.
   */
  private String messages() {
    List<String> sms = columns("sms");
    List<String> pdu = columns("pdu");
    java.util.LinkedHashSet<String> all = new java.util.LinkedHashSet<>(sms);
    all.addAll(pdu);
    StringBuilder smsSelect = new StringBuilder("SELECT 'sms' AS transport_type, date AS normalized_date");
    StringBuilder mmsSelect =
        new StringBuilder("SELECT 'mms' AS transport_type, date * 1000 AS normalized_date");
    for (String column : all) {
      smsSelect.append(", ").append(sms.contains(column) ? column : "NULL AS " + column);
      mmsSelect.append(", ").append(pdu.contains(column) ? column : "NULL AS " + column);
    }
    db.execSQL("DROP VIEW IF EXISTS temp.messages_view");
    db.execSQL(
        "CREATE TEMP VIEW messages_view AS "
            + smsSelect
            + " FROM sms UNION ALL "
            + mmsSelect
            + " FROM pdu");
    return "messages_view";
  }

  /**
   * The conversations as apps read them: {@code threads}, with each one's id also as {@code
   * thread_id} (the columns of {@code content://sms/conversations}).
   */
  private String conversations() {
    db.execSQL("DROP VIEW IF EXISTS temp.conversations_view");
    db.execSQL(
        "CREATE TEMP VIEW conversations_view AS SELECT *, _id AS thread_id, message_count AS"
            + " msg_count FROM threads");
    return "conversations_view";
  }

  @Override
  public synchronized Uri insert(Uri uri, ContentValues values) {
    Target target = target(uri);
    if (target == null || target.id() >= 0) return null;
    String table = target.table();
    if (table.equals("threads")) return null;
    ContentValues row = values == null ? new ContentValues() : new ContentValues(values);
    List<String> path = uri.getPathSegments();
    String box = path.isEmpty() ? null : path.get(0);
    if (table.equals("sms")) {
      if (!row.containsKey("type")) row.put("type", box == null ? 1 : SMS_BOXES.getOrDefault(box, 1));
      if (!row.containsKey("date")) row.put("date", SimulatorClock.nowMillis());
      if (!row.containsKey("thread_id") || row.getAsLong("thread_id") == null) {
        String address = row.getAsString("address");
        row.put("thread_id", threadId(address == null ? List.of() : List.of(address)));
      }
    } else if (table.equals("pdu")) {
      if (!row.containsKey("msg_box")) row.put("msg_box", box == null ? 1 : MMS_BOXES.getOrDefault(box, 1));
      if (!row.containsKey("date")) row.put("date", SimulatorClock.nowMillis() / 1000);
      if (!row.containsKey("thread_id") || row.getAsLong("thread_id") == null) {
        row.put("thread_id", threadId(List.of()));
      }
    } else if (table.equals("part") && target.where() != null) {
      row.put("mid", Long.parseLong(path.get(0)));
    } else if (table.equals("addr") && target.where() != null) {
      row.put("msg_id", Long.parseLong(path.get(0)));
    }
    for (String key : row.keySet()) addColumn(table, key);
    long id = db.insertOrThrow(table, null, row);
    if (table.equals("part") && row.getAsString("_data") == null && row.getAsString("text") == null) {
      ContentValues data = new ContentValues();
      data.put("_data", partFile(id).getPath());
      db.update("part", data, "_id=" + id, null);
    }
    if (table.equals("sms") || table.equals("pdu")) updateThread(row.getAsLong("thread_id"));
    changed();
    if (table.equals("part")) return Uri.parse("content://mms/part/" + id);
    if (table.equals("addr")) return Uri.parse("content://mms/" + row.get("msg_id") + "/addr/" + id);
    return ContentUris.withAppendedId(
        Uri.parse("content://" + (table.equals("pdu") ? MMS : SMS)), id);
  }

  @Override
  public synchronized int update(
      Uri uri, ContentValues values, String selection, String[] selectionArgs) {
    Target target = target(uri);
    if (target == null || values == null) return 0;
    String table = target.table();
    for (String key : values.keySet()) addColumn(table, key);
    String where = and(and(selection, target.where()), idClause(target));
    for (int attempt = 0; ; attempt++) {
      try {
        List<Long> threads = threadsOf(table, where, selectionArgs);
        int count = db.update(table, values, where, selectionArgs);
        if (count > 0) {
          for (Long thread : threads) updateThread(thread);
          if (values.containsKey("thread_id")) updateThread(values.getAsLong("thread_id"));
          changed();
        }
        return count;
      } catch (SQLiteException e) {
        if (attempt >= 64 || !addMissingColumn(table, e)) throw e;
      }
    }
  }

  @Override
  public synchronized int delete(Uri uri, String selection, String[] selectionArgs) {
    Target target = target(uri);
    if (target == null) return 0;
    String table = target.table();
    String where = and(and(selection, target.where()), idClause(target));
    for (int attempt = 0; ; attempt++) {
      try {
        int count;
        if (table.equals("threads")) {
          // A conversation goes with its messages; [where] is the app's, on the conversations.
          List<Long> ids = new ArrayList<>();
          try (Cursor c = db.query(conversations(), new String[] {"_id"}, where, selectionArgs, null, null, null)) {
            while (c.moveToNext()) ids.add(c.getLong(0));
          }
          for (Long id : ids) deleteThread(id);
          count = ids.size();
        } else if (table.equals("sms") && target.where() != null && target.where().startsWith("thread_id=")
            && selection == null) {
          long thread = Long.parseLong(target.where().substring("thread_id=".length()));
          count = deleteThread(thread);
        } else {
          List<Long> threads = threadsOf(table, where, selectionArgs);
          if (table.equals("pdu")) deleteParts(where, selectionArgs);
          count = db.delete(table, where, selectionArgs);
          for (Long thread : threads) updateThread(thread);
        }
        if (count > 0) changed();
        return count;
      } catch (SQLiteException e) {
        if (attempt >= 64 || !addMissingColumn(table, e)) throw e;
      }
    }
  }

  /** Deletes conversation [thread]: its messages, and itself. Returns the messages deleted. */
  private int deleteThread(long thread) {
    deleteParts("thread_id=" + thread, null);
    int count = db.delete("sms", "thread_id=" + thread, null);
    count += db.delete("pdu", "thread_id=" + thread, null);
    db.delete("threads", "_id=" + thread, null);
    return count;
  }

  private void deleteParts(String where, String[] args) {
    List<Long> messages = new ArrayList<>();
    try (Cursor c = db.query("pdu", new String[] {"_id"}, where, args, null, null, null)) {
      while (c.moveToNext()) messages.add(c.getLong(0));
    }
    for (Long message : messages) {
      db.delete("part", "mid=" + message, null);
      db.delete("addr", "msg_id=" + message, null);
    }
  }

  @Override
  public String getType(Uri uri) {
    Target target = target(uri);
    if (target == null) return null;
    if (target.table().equals("part")) {
      if (target.id() < 0) return null;
      try (Cursor c = db.query("part", new String[] {"ct"}, "_id=" + target.id(), null, null, null, null)) {
        return c.moveToFirst() ? c.getString(0) : null;
      }
    }
    String kind = target.table().equals("pdu") ? "mms" : target.table().equals("sms") ? "sms" : "mms-sms";
    return target.id() >= 0
        ? "vnd.android.cursor.item/" + kind
        : "vnd.android.cursor.dir/" + kind;
  }

  /** A multimedia part's data: the file its {@code _data} names, as the platform keeps it. */
  @Override
  public ParcelFileDescriptor openFile(Uri uri, String mode) throws FileNotFoundException {
    Target target = target(uri);
    if (target == null || !target.table().equals("part") || target.id() < 0) {
      throw new FileNotFoundException(uri.toString());
    }
    String path;
    synchronized (this) {
      try (Cursor c = db.query("part", new String[] {"_data"}, "_id=" + target.id(), null, null, null, null)) {
        path = c.moveToFirst() ? c.getString(0) : null;
      }
    }
    if (path == null) throw new FileNotFoundException(uri.toString());
    File file = new File(path);
    if (mode.contains("w")) {
      file.getParentFile().mkdirs();
      try {
        file.createNewFile();
      } catch (IOException e) {
        throw new FileNotFoundException(e.getMessage());
      }
    }
    return ParcelFileDescriptor.open(file, ParcelFileDescriptor.parseMode(mode));
  }

  private File partFile(long id) {
    Context context = getContext();
    File dir = new File(context != null ? context.getCacheDir() : new File(System.getProperty("java.io.tmpdir")), "telephony-parts");
    return new File(dir, "part" + id);
  }

  /**
   * The conversation of [recipients], made if there is none: their canonical addresses' ids, in
   * order, are its {@code recipient_ids}.
   */
  private long threadId(List<String> recipients) {
    TreeSet<Long> ids = new TreeSet<>();
    for (String recipient : recipients) {
      if (recipient != null && !recipient.isEmpty()) ids.add(canonicalAddress(recipient));
    }
    StringBuilder key = new StringBuilder();
    for (Long id : ids) {
      if (key.length() > 0) key.append(' ');
      key.append(id);
    }
    try (Cursor c = db.query("threads", new String[] {"_id"}, "recipient_ids=?", new String[] {key.toString()}, null, null, null)) {
      if (c.moveToFirst()) return c.getLong(0);
    }
    ContentValues thread = new ContentValues();
    thread.put("recipient_ids", key.toString());
    thread.put("date", SimulatorClock.nowMillis());
    thread.put("type", ids.size() > 1 ? 1 : 0);
    return db.insertOrThrow("threads", null, thread);
  }

  /** The id of [address] in {@code canonical_addresses}, matching a number's digits alone. */
  private long canonicalAddress(String address) {
    String key = digits(address);
    try (Cursor c = db.query("canonical_addresses", new String[] {"_id", "address"}, null, null, null, null, null)) {
      while (c.moveToNext()) {
        String known = c.getString(1);
        if (known.equalsIgnoreCase(address) || (!key.isEmpty() && key.equals(digits(known)))) {
          return c.getLong(0);
        }
      }
    }
    ContentValues row = new ContentValues();
    row.put("address", address);
    return db.insertOrThrow("canonical_addresses", null, row);
  }

  /** A phone number's dialable characters, or empty for an address that is not one. */
  private static String digits(String address) {
    if (address.indexOf('@') >= 0) return "";
    StringBuilder digits = new StringBuilder();
    for (int i = 0; i < address.length(); i++) {
      char c = address.charAt(i);
      if (Character.isDigit(c) || c == '+') digits.append(c);
      else if (Character.isLetter(c)) return "";
    }
    return digits.toString();
  }

  /** The conversations of the rows of [table] that [where] matches, before a change to them. */
  private List<Long> threadsOf(String table, String where, String[] args) {
    List<Long> threads = new ArrayList<>();
    if (!table.equals("sms") && !table.equals("pdu")) return threads;
    try (Cursor c = db.query(true, table, new String[] {"thread_id"}, where, args, null, null, null, null)) {
      while (c.moveToNext()) if (!c.isNull(0)) threads.add(c.getLong(0));
    }
    return threads;
  }

  /**
   * [thread]'s date, snippet, message count and read state from its messages, as the platform's
   * triggers keep them (a multimedia message's date is in seconds).
   */
  private void updateThread(Long thread) {
    if (thread == null) return;
    ContentValues values = new ContentValues();
    long date = 0;
    String snippet = null;
    int count = 0;
    int unread = 0;
    try (Cursor c =
        db.rawQuery(
            "SELECT date, body, read FROM sms WHERE thread_id=? AND type!=3"
                + " UNION ALL SELECT date * 1000, sub, read FROM pdu WHERE thread_id=? AND msg_box!=3"
                + " ORDER BY 1",
            new String[] {Long.toString(thread), Long.toString(thread)})) {
      while (c.moveToNext()) {
        count++;
        if (c.getLong(0) >= date) {
          date = c.getLong(0);
          snippet = c.getString(1);
        }
        if (c.getInt(2) == 0) unread++;
      }
    }
    values.put("message_count", count);
    if (count > 0) {
      values.put("date", date);
      values.put("snippet", snippet);
    }
    values.put("read", unread == 0 ? 1 : 0);
    db.update("threads", values, "_id=" + thread, null);
  }

  /**
   * Tells the observers of the messages and conversations, as the platform's provider does; each
   * authority's root is told, and Robolectric's resolver tells those of its descendants.
   */
  private void changed() {
    Context context = getContext();
    if (context == null) return;
    for (String uri :
        List.of(
            "content://sms",
            "content://mms",
            "content://mms-sms/",
            "content://mms-sms/conversations",
            "content://sms/conversations")) {
      context.getContentResolver().notifyChange(Uri.parse(uri), null);
    }
  }

  private static String idClause(Target target) {
    return target.id() >= 0 ? "_id=" + target.id() : null;
  }

  private static String and(String a, String b) {
    if (a == null || a.isEmpty()) return b;
    if (b == null || b.isEmpty()) return a;
    return "(" + a + ") AND (" + b + ")";
  }

  private List<String> columns(String table) {
    List<String> names = new ArrayList<>();
    try (Cursor c = db.rawQuery("PRAGMA table_info(" + table + ")", null)) {
      while (c.moveToNext()) names.add(c.getString(1));
    }
    return names;
  }

  private void addColumn(String table, String column) {
    if (!IDENTIFIER.matcher(column).matches() || columns(table).contains(column)) return;
    db.execSQL("ALTER TABLE " + table + " ADD COLUMN " + column);
  }

  /** Adds the column [e] says [table] lacks; false if it says something else. */
  private boolean addMissingColumn(String table, SQLiteException e) {
    Matcher m = MISSING_COLUMN.matcher(String.valueOf(e.getMessage()));
    if (!m.find()) return false;
    String column = m.group(1);
    int dot = column.lastIndexOf('.');
    if (dot >= 0) column = column.substring(dot + 1);
    if (columns(table).contains(column)) return false;
    addColumn(table, column);
    return true;
  }
}
