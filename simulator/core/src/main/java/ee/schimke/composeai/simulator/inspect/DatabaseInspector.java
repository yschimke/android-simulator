package ee.schimke.composeai.simulator.inspect;

import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteDatabase;
import java.io.File;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The control channel's {@code db} command: Android Studio's Database Inspector for the app's
 * SQLite databases.
 *
 * <p>With no {@code sql}, it lists the databases: the files in the app's {@code databases/}
 * directory and every database the app has open, in-memory ones included, each with its tables,
 * views and their columns. With {@code sql}, it runs the statement on the app's <b>live</b>
 * connection when the app has the database open ({@code SQLiteDatabase}, which Room and {@code
 * SupportSQLiteOpenHelper} open underneath), so it sees what the app sees, WAL state and in-memory
 * databases included; otherwise on the file, opened read-only. The simulator runs SQLite natively
 * (Robolectric's {@code NATIVE} mode), so the platform's own {@code SQLiteDatabase} tracks what is
 * open ({@code getActiveDatabases}, as {@code dumpsys dbinfo} reads it).
 *
 * <p>A statement that changes anything needs {@code "write":true}; after one, each Room {@code
 * InvalidationTracker} ({@link RoomTrackers}) refreshes, so the app's {@code Flow}s and {@code
 * LiveData} queries re-emit, as Studio's inspector does.
 */
public final class DatabaseInspector {

  /** Rows a query returns unless {@code limit} says otherwise. */
  static final int DEFAULT_LIMIT = 200;

  private DatabaseInspector() {}

  public static JSONObject command(Context context, JSONObject c) throws JSONException {
    String name = c.optString("name", null);
    String sql = c.optString("sql", null);
    boolean sqlite3 = "sqlite3".equals(c.optString("format", null));
    if (sql == null || sql.trim().isEmpty()) {
      if (name == null) return list(context);
      JSONObject database = describe(context, name);
      JSONObject out = new JSONObject().put("database", database);
      if (sqlite3) out.put("output", dot(database, c.optString("dot", "tables")));
      return out;
    }
    if (name == null) throw new IllegalArgumentException("db: sql needs a database name");
    // sqlite3 prints every row.
    int limit = c.optInt("limit", sqlite3 ? Integer.MAX_VALUE : DEFAULT_LIMIT);
    JSONObject out =
        query(context, name, sql, c.optJSONArray("args"), limit, c.optBoolean("write", false));
    if (sqlite3) out.put("output", listMode(out));
    return out;
  }

  /** sqlite3's {@code .tables} (names, space-separated) or {@code .schema} (each statement). */
  static String dot(JSONObject database, String dot) throws JSONException {
    JSONArray tables = database.optJSONArray("tables");
    StringBuilder out = new StringBuilder();
    if (tables == null) return "";
    for (int i = 0; i < tables.length(); i++) {
      JSONObject table = tables.getJSONObject(i);
      String name = table.getString("name");
      if (name.startsWith("sqlite_")) continue;
      if (dot.equals("schema")) {
        if (table.has("sql")) out.append(table.getString("sql")).append(";\n");
      } else {
        if (out.length() > 0) out.append("  ");
        out.append(name);
      }
    }
    return dot.equals("schema") ? out.toString() : out.append('\n').toString();
  }

  /** Rows as sqlite3's default list mode prints them: {@code |} between values, NULL empty. */
  static String listMode(JSONObject result) throws JSONException {
    JSONArray rows = result.optJSONArray("rows");
    if (rows == null) return "";
    StringBuilder out = new StringBuilder();
    for (int r = 0; r < rows.length(); r++) {
      JSONArray row = rows.getJSONArray(r);
      for (int i = 0; i < row.length(); i++) {
        if (i > 0) out.append('|');
        Object value = row.get(i);
        if (value == JSONObject.NULL) continue;
        if (value instanceof JSONObject blob) {
          out.append(
              new String(
                  Base64.getDecoder().decode(blob.getString("base64")),
                  java.nio.charset.StandardCharsets.UTF_8));
        } else {
          out.append(value);
        }
      }
      out.append('\n');
    }
    return out.toString();
  }

  /** The databases, each described: open ones first (by path), then files nobody has open. */
  static JSONObject list(Context context) throws JSONException {
    JSONArray out = new JSONArray();
    Map<String, Entry> entries = entries(context);
    for (Entry entry : entries.values()) out.put(describe(entry));
    return new JSONObject()
        .put("databases", out)
        .put("dir", databasesDir(context).getAbsolutePath());
  }

  /** One database, by [name]. */
  static JSONObject describe(Context context, String name) throws JSONException {
    return describe(find(context, name));
  }

  /** A database the app has open or has on disk. */
  static final class Entry {
    final String name;
    final File file;
    final SQLiteDatabase live;

    Entry(String name, File file, SQLiteDatabase live) {
      this.name = name;
      this.file = file;
      this.live = live;
    }

    boolean inMemory() {
      return file == null;
    }
  }

  /**
   * Every database, by name: a file's name in {@code databases/} (or its absolute path when it is
   * elsewhere), and {@code :memory:} / {@code :memory:1} … for in-memory ones, in the order the
   * app opened them.
   */
  static Map<String, Entry> entries(Context context) {
    Map<String, Entry> out = new LinkedHashMap<>();
    File dir = databasesDir(context);
    int memory = 0;
    for (SQLiteDatabase db : activeDatabases()) {
      if (!db.isOpen()) continue;
      String path = db.getPath();
      if (path == null || path.equals(":memory:") || path.isEmpty()) {
        String name = memory == 0 ? ":memory:" : ":memory:" + memory;
        memory++;
        out.put(name, new Entry(name, null, db));
        continue;
      }
      File file = new File(path);
      String name = dir.equals(file.getParentFile()) ? file.getName() : file.getAbsolutePath();
      out.putIfAbsent(name, new Entry(name, file, db));
    }
    File[] files = dir.listFiles();
    if (files != null) {
      java.util.Arrays.sort(files);
      for (File file : files) {
        if (!file.isFile() || isSidecar(file.getName())) continue;
        out.putIfAbsent(file.getName(), new Entry(file.getName(), file, null));
      }
    }
    return out;
  }

  static Entry find(Context context, String name) {
    Map<String, Entry> entries = entries(context);
    Entry entry = entries.get(name);
    if (entry != null) return entry;
    // A path: the app's databases/x.db, or /data/data/<pkg>/databases/x.db as adb names it.
    String base = new File(name).getName();
    entry = entries.get(base);
    if (entry != null && !entry.inMemory()) return entry;
    for (Entry e : entries.values()) {
      if (e.file != null && e.file.getAbsolutePath().equals(name)) return e;
    }
    throw new IllegalArgumentException(
        "no database '" + name + "' (have: " + String.join(", ", entries.keySet()) + ")");
  }

  private static File databasesDir(Context context) {
    return context.getDatabasePath("x").getParentFile();
  }

  /** SQLite's own files beside a database: its journal, WAL and shared memory. */
  private static boolean isSidecar(String name) {
    return name.endsWith("-journal") || name.endsWith("-wal") || name.endsWith("-shm")
        || name.endsWith("-mj") || name.endsWith(".lck");
  }

  /** The platform's open databases ({@code SQLiteDatabase.getActiveDatabases}, hidden). */
  @SuppressWarnings("unchecked")
  static List<SQLiteDatabase> activeDatabases() {
    try {
      Method method = SQLiteDatabase.class.getDeclaredMethod("getActiveDatabases");
      method.setAccessible(true);
      return new ArrayList<>((List<SQLiteDatabase>) method.invoke(null));
    } catch (ReflectiveOperationException | RuntimeException e) {
      return new ArrayList<>();
    }
  }

  private static JSONObject describe(Entry entry) throws JSONException {
    JSONObject out = new JSONObject().put("name", entry.name).put("open", entry.live != null);
    if (entry.file != null) {
      out.put("path", entry.file.getAbsolutePath()).put("size", entry.file.length());
    } else {
      out.put("inMemory", true);
    }
    try (Handle handle = open(entry, false)) {
      SQLiteDatabase db = handle.db;
      out.put("version", db.getVersion());
      JSONArray tables = new JSONArray();
      boolean room = false;
      try (Cursor c =
          db.rawQuery(
              "SELECT type, name, sql FROM sqlite_master WHERE type IN ('table', 'view')"
                  + " ORDER BY name",
              null)) {
        while (c.moveToNext()) {
          String table = c.getString(1);
          if (table.equals("room_master_table")) room = true;
          JSONObject t =
              new JSONObject()
                  .put("name", table)
                  .put("type", c.getString(0))
                  .put("internal", table.startsWith("sqlite_") || table.equals("android_metadata")
                      || table.equals("room_master_table"))
                  .put("columns", columns(db, table));
          if (!c.isNull(2)) t.put("sql", c.getString(2));
          tables.put(t);
        }
      }
      out.put("tables", tables);
      if (room) out.put("room", true);
    } catch (RuntimeException e) {
      out.put("error", String.valueOf(e.getMessage()));
    }
    return out;
  }

  private static JSONArray columns(SQLiteDatabase db, String table) throws JSONException {
    JSONArray out = new JSONArray();
    try (Cursor c = db.rawQuery("PRAGMA table_info(" + DatabaseUtils.sqlEscapeString(table) + ")",
        null)) {
      while (c.moveToNext()) {
        JSONObject column =
            new JSONObject()
                .put("name", c.getString(c.getColumnIndexOrThrow("name")))
                .put("type", c.getString(c.getColumnIndexOrThrow("type")))
                .put("notNull", c.getInt(c.getColumnIndexOrThrow("notnull")) != 0);
        int pk = c.getInt(c.getColumnIndexOrThrow("pk"));
        if (pk > 0) column.put("primaryKey", pk);
        int dflt = c.getColumnIndexOrThrow("dflt_value");
        if (!c.isNull(dflt)) column.put("default", c.getString(dflt));
        out.put(column);
      }
    }
    return out;
  }

  /** The live connection, or the file opened for this request and closed after it. */
  private static final class Handle implements AutoCloseable {
    final SQLiteDatabase db;
    final boolean owned;

    Handle(SQLiteDatabase db, boolean owned) {
      this.db = db;
      this.owned = owned;
    }

    @Override
    public void close() {
      if (owned) db.close();
    }
  }

  private static Handle open(Entry entry, boolean write) {
    if (entry.live != null && entry.live.isOpen()) return new Handle(entry.live, false);
    if (entry.file == null) throw new IllegalStateException(entry.name + " is closed");
    int flags =
        (write ? SQLiteDatabase.OPEN_READWRITE : SQLiteDatabase.OPEN_READONLY)
            | SQLiteDatabase.NO_LOCALIZED_COLLATORS;
    return new Handle(SQLiteDatabase.openDatabase(entry.file.getPath(), null, flags), true);
  }

  /** Whether [sql] only reads: a {@code SELECT}, or a {@code PRAGMA} that sets nothing. */
  public static boolean readsOnly(String sql) {
    int type = DatabaseUtils.getSqlStatementType(sql);
    if (type == DatabaseUtils.STATEMENT_SELECT) return true;
    if (type == DatabaseUtils.STATEMENT_PRAGMA) return pragmaReads(sql);
    String head = sql.trim().toUpperCase(Locale.ROOT);
    return head.startsWith("EXPLAIN") || head.startsWith("WITH") && !head.matches(
        "(?s).*\\b(INSERT|UPDATE|DELETE|REPLACE)\\b.*");
  }

  /** PRAGMAs whose argument names what to read, not a value to set. */
  private static final java.util.Set<String> READING_PRAGMAS =
      new java.util.HashSet<>(
          java.util.Arrays.asList(
              "table_info",
              "table_xinfo",
              "table_list",
              "index_info",
              "index_xinfo",
              "index_list",
              "foreign_key_list",
              "foreign_key_check",
              "integrity_check",
              "quick_check"));

  /** PRAGMAs that act with no argument: they change the file (or the connection), not report. */
  private static final java.util.Set<String> ACTING_PRAGMAS =
      new java.util.HashSet<>(
          java.util.Arrays.asList(
              "incremental_vacuum", "optimize", "wal_checkpoint", "shrink_memory"));

  private static final String NAME = "(?:\\w+|\"[^\"]*\"|`[^`]*`|\\[[^\\]]*\\])";

  /** The whole statement: {@code PRAGMA [schema.]name [(argument)] [;]}, nothing else. */
  private static final Pattern PRAGMA =
      Pattern.compile(
          "(?is)\\s*PRAGMA\\s+(?:"
              + NAME
              + "\\s*\\.\\s*)?[\"`\\[]?(\\w+)[\"`\\]]?\\s*(\\(\\s*[^()]*\\))?\\s*;?\\s*");

  private static final Pattern COMMENT = Pattern.compile("(?s)--[^\\n]*|/\\*.*?(?:\\*/|$)");

  /**
   * Whether a PRAGMA only reads: {@code PRAGMA user_version} and {@code PRAGMA table_info(t)} do;
   * {@code PRAGMA user_version = 3} and {@code PRAGMA user_version(3)} set it. Comments are dropped
   * first, and anything else (an assignment however written, a second statement) is a write.
   */
  static boolean pragmaReads(String sql) {
    java.util.regex.Matcher m = PRAGMA.matcher(COMMENT.matcher(sql).replaceAll(" "));
    if (!m.matches()) return false;
    String pragma = m.group(1).toLowerCase(Locale.ROOT);
    if (m.group(2) != null) return READING_PRAGMAS.contains(pragma);
    return !ACTING_PRAGMAS.contains(pragma);
  }

  static JSONObject query(
      Context context, String name, String sql, JSONArray args, int limit, boolean write)
      throws JSONException {
    Entry entry = find(context, name);
    boolean reads = readsOnly(sql);
    if (!reads && !write) {
      throw new IllegalArgumentException(
          "db: this statement changes the database; send \"write\":true to run it");
    }
    Object[] bind = bindArgs(args);
    JSONObject out = new JSONObject().put("name", entry.name).put("live", entry.live != null);
    try (Handle handle = open(entry, !reads)) {
      SQLiteDatabase db = handle.db;
      // rawQuery(sql, String[]) binds each argument with bindString, which refuses null and turns
      // a number into text: bind through the cursor factory instead, each as its JSON type.
      SQLiteDatabase.CursorFactory binding =
            (database, driver, editTable, program) -> {
              bind(program, bind);
              return new android.database.sqlite.SQLiteCursor(driver, editTable, program);
            };
      int type = DatabaseUtils.getSqlStatementType(sql);
      // A PRAGMA answers with rows, a setting's (`journal_mode = WAL` says `wal`) or a
      // checkpoint's: through a cursor, as SQLiteStatement refuses a statement that returns rows.
      if (reads || type == DatabaseUtils.STATEMENT_PRAGMA) {
        try (Cursor c = db.rawQueryWithFactory(binding, sql, null, null)) {
          rows(c, Math.max(0, limit), out);
        }
        if (!reads && entry.live != null) out.put("invalidated", RoomTrackers.refreshAll());
        return out;
      }
      // A change runs in a transaction, so the statement and changes() / last_insert_rowid() all
      // run on the primary connection, where SQLite counts them. VACUUM and the like refuse a
      // transaction, and count nothing: they run on their own.
      boolean counted =
          type == DatabaseUtils.STATEMENT_UPDATE || type == DatabaseUtils.STATEMENT_DDL;
      if (counted) db.beginTransaction();
      try {
        try (android.database.sqlite.SQLiteStatement statement = db.compileStatement(sql)) {
          bind(statement, bind);
          // STATEMENT_UPDATE: INSERT, REPLACE, UPDATE and DELETE.
          if (type == DatabaseUtils.STATEMENT_UPDATE) {
            out.put("changes", statement.executeUpdateDelete());
          } else {
            statement.execute();
          }
          String head = sql.trim().toUpperCase(Locale.ROOT);
          if (counted && (head.startsWith("INSERT") || head.startsWith("REPLACE"))) {
            try (android.database.sqlite.SQLiteStatement rowId =
                db.compileStatement("SELECT last_insert_rowid()")) {
              out.put("lastInsertRowId", rowId.simpleQueryForLong());
            }
          }
        }
        if (counted) db.setTransactionSuccessful();
      } finally {
        if (counted) db.endTransaction();
      }
      if (entry.live != null) out.put("invalidated", RoomTrackers.refreshAll());
      return out;
    }
  }

  /**
   * The arguments as SQLite should see them: a JSON number stays a number (so {@code COUNT(*) > ?}
   * compares numbers), a boolean is 1 or 0, {@code {"base64":…}} is a blob, null is NULL, and the
   * rest is text.
   */
  private static Object[] bindArgs(JSONArray args) throws JSONException {
    if (args == null || args.length() == 0) return null;
    Object[] out = new Object[args.length()];
    for (int i = 0; i < out.length; i++) {
      Object value = args.isNull(i) ? null : args.get(i);
      if (value instanceof Boolean) value = ((Boolean) value) ? 1L : 0L;
      else if (value instanceof Integer || value instanceof Long) {
        value = ((Number) value).longValue();
      } else if (value instanceof Number) {
        double d = ((Number) value).doubleValue();
        value = d == Math.rint(d) && Math.abs(d) < 9e15 ? (Object) (long) d : (Object) d;
      } else if (value instanceof JSONObject && ((JSONObject) value).has("base64")) {
        value = Base64.getDecoder().decode(((JSONObject) value).getString("base64"));
      } else if (value != null && !(value instanceof String)) {
        value = String.valueOf(value);
      }
      out[i] = value;
    }
    return out;
  }

  private static void bind(android.database.sqlite.SQLiteProgram program, Object[] args) {
    if (args == null) return;
    for (int i = 0; i < args.length; i++) {
      Object value = args[i];
      if (value == null) program.bindNull(i + 1);
      else if (value instanceof Long) program.bindLong(i + 1, (Long) value);
      else if (value instanceof Double) program.bindDouble(i + 1, (Double) value);
      else if (value instanceof byte[]) program.bindBlob(i + 1, (byte[]) value);
      else program.bindString(i + 1, (String) value);
    }
  }

  private static void rows(Cursor c, int limit, JSONObject out) throws JSONException {
    JSONArray columns = new JSONArray();
    for (String column : c.getColumnNames()) columns.put(column);
    JSONArray rows = new JSONArray();
    int count = 0;
    boolean truncated = false;
    while (c.moveToNext()) {
      if (count >= limit) {
        truncated = true;
        break;
      }
      JSONArray row = new JSONArray();
      for (int i = 0; i < c.getColumnCount(); i++) row.put(value(c, i));
      rows.put(row);
      count++;
    }
    out.put("columns", columns).put("rows", rows).put("count", count);
    if (truncated) out.put("truncated", true);
  }

  private static Object value(Cursor c, int i) throws JSONException {
    switch (c.getType(i)) {
      case Cursor.FIELD_TYPE_NULL:
        return JSONObject.NULL;
      case Cursor.FIELD_TYPE_INTEGER:
        return c.getLong(i);
      case Cursor.FIELD_TYPE_FLOAT:
        return c.getDouble(i);
      case Cursor.FIELD_TYPE_BLOB:
        return new JSONObject().put("base64", Base64.getEncoder().encodeToString(c.getBlob(i)));
      default:
        return c.getString(i);
    }
  }
}
