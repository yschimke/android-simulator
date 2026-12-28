package ee.schimke.composeai.simulator.apksim.appdata;

import android.content.Context;
import android.database.Cursor;
import android.database.DatabaseUtils;
import android.database.sqlite.SQLiteCursor;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteProgram;
import android.database.sqlite.SQLiteStatement;
import android.os.Environment;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Base64;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * {@code db}: what the app keeps in SQLite, read and changed as Android Studio's Database Inspector does it.
 *
 * <p>A database that the app has open is asked through the app's own SQLiteDatabase, so rows still in its WAL and
 * databases in memory are there; another is opened from its file, for the one statement.
 */
final class Databases {
  private static final String USAGE =
      "error: usage: db [NAME [write] [limit=N] [args=BASE64_OF_A_JSON_ARRAY] SQL|sql=BASE64]";
  private static final int LIMIT = 200;
  private static final String MEMORY = ":memory:";
  private static final String[] BESIDE = {"-journal", "-wal", "-shm", "-mj", ".lck"};

  private Databases() {}

  /** A database that the app has open (`live`) or has a file of, or both. */
  private record Database(String name, File file, SQLiteDatabase live) {}

  static String answer(Context app, String[] a) throws JSONException {
    if (a.length == 1) {
      JSONArray all = new JSONArray();
      for (Database d : databases(app).values()) all.put(describe(d));
      return new JSONObject().put("databases", all).toString();
    }
    Database d = find(app, Words.plain(a[1]));
    boolean write = false;
    int limit = LIMIT;
    Object[] args = {};
    String sql = null;
    for (int i = 2; i < a.length && sql == null; i++) {
      if (a[i].equals("write")) write = true;
      else if (a[i].startsWith("limit=")) limit = number(a[i].substring("limit=".length()));
      else if (a[i].startsWith("args=")) args = args(Words.text64(a[i].substring("args=".length()), USAGE));
      else if (a[i].startsWith("sql=")) sql = Words.text64(a[i].substring("sql=".length()), USAGE);
      else sql = String.join(" ", Arrays.copyOfRange(a, i, a.length));
    }
    if (sql == null) {
      if (a.length > 2) throw new Words.Usage(USAGE);
      return describe(d).toString();
    }
    return run(d, sql, args, limit, write).toString();
  }

  private static int number(String s) {
    if (!s.matches("\\d{1,9}")) throw new Words.Usage(USAGE);
    return Integer.parseInt(s);
  }

  /** By number, so that a name stays one database's while others come and go. */
  private static final Map<SQLiteDatabase, Integer> IN_MEMORY = new WeakHashMap<>();
  private static int inMemory;

  private static synchronized String inMemory(SQLiteDatabase db) {
    int number = IN_MEMORY.computeIfAbsent(db, k -> inMemory++);
    return MEMORY + (number == 0 ? "" : number);
  }

  /** The open ones first, then the files that nobody has open. */
  private static Map<String, Database> databases(Context app) {
    Map<String, Database> all = new LinkedHashMap<>();
    File dir = app.getDatabasePath("x").getParentFile();
    for (SQLiteDatabase db : open()) {
      String path = db.getPath();
      if (path == null || path.isEmpty() || path.equals(MEMORY)) {
        String name = inMemory(db);
        all.put(name, new Database(name, null, db));
        continue;
      }
      File file = new File(path);
      if (!kept(app, file)) continue;
      String name = dir.equals(file.getParentFile()) ? file.getName() : path;
      all.putIfAbsent(name, new Database(name, file, db));
    }
    File[] files = dir.listFiles(f -> f.isFile() && Arrays.stream(BESIDE).noneMatch(f.getName()::endsWith));
    if (files == null) return all;
    Arrays.sort(files);
    for (File f : files) all.putIfAbsent(f.getName(), new Database(f.getName(), f, null));
    return all;
  }

  /** Whether a file is the app's to keep: apksim's MediaStore, which on a device is another process, has one elsewhere. */
  private static boolean kept(Context app, File file) {
    return file.toPath().startsWith(app.getDataDir().toPath())
        || file.toPath().startsWith(Environment.getExternalStorageDirectory().toPath());
  }

  /** What `dumpsys dbinfo` goes by. */
  @SuppressWarnings("unchecked")
  private static List<SQLiteDatabase> open() {
    try {
      Method m = SQLiteDatabase.class.getDeclaredMethod("getActiveDatabases");
      m.setAccessible(true);
      List<SQLiteDatabase> open = new ArrayList<>((List<SQLiteDatabase>) m.invoke(null));
      open.removeIf(db -> !db.isOpen());
      return open;
    } catch (ReflectiveOperationException e) {
      throw new IllegalStateException(e);
    }
  }

  private static Database find(Context app, String name) {
    Map<String, Database> all = databases(app);
    Database d = all.get(name);
    // As adb names it (databases/x.db, /data/data/PKG/databases/x.db), or by its file's name where there is one of that.
    if (d == null) {
      String file = new File(name).getName();
      List<Database> of = all.values().stream().filter(o -> o.file != null && o.file.getName().equals(file)).toList();
      if (of.size() == 1) d = of.get(0);
    }
    if (d == null) throw new Words.Usage("error: no database " + name + (all.isEmpty() ? " (the app has none)" : " (there are " + String.join(", ", all.keySet()) + ")"));
    return d;
  }

  private interface Work<R> {
    R on(SQLiteDatabase db) throws JSONException;
  }

  private static <R> R with(Database d, boolean write, Work<R> work) throws JSONException {
    if (d.live != null) return work.on(d.live);
    int mode = write ? SQLiteDatabase.OPEN_READWRITE : SQLiteDatabase.OPEN_READONLY;
    if (write && wal(d.file)) mode |= SQLiteDatabase.ENABLE_WRITE_AHEAD_LOGGING;
    // Its own corruption handler: the default one deletes the file.
    try (SQLiteDatabase db = SQLiteDatabase.openDatabase(d.file.getPath(), null, mode | SQLiteDatabase.NO_LOCALIZED_COLLATORS,
        broken -> { })) {
      return work.on(db);
    }
  }

  private static boolean beside(File file, String ending) {
    return new File(file.getPath() + ending).exists();
  }

  /** Whether the file says WAL, by its header: opened without the flag, it would be changed to another journal. */
  private static boolean wal(File file) {
    byte[] header = new byte[19];
    try (InputStream in = Files.newInputStream(file.toPath())) {
      return in.readNBytes(header, 0, header.length) == header.length && header[18] == 2;
    } catch (IOException e) {
      return false;
    }
  }

  private static JSONObject describe(Database d) throws JSONException {
    JSONObject o = new JSONObject().put("name", d.name).put("open", d.live != null);
    if (d.file == null) o.put("inMemory", true);
    else o.put("path", d.file.getPath()).put("size", d.file.length());
    try {
      return with(d, false, db -> {
        o.put("version", db.getVersion());
        JSONArray tables = new JSONArray();
        try (Cursor c = db.rawQuery("SELECT type, name, sql FROM sqlite_master WHERE type IN ('table', 'view') ORDER BY name", null)) {
          while (c.moveToNext()) {
            String name = c.getString(1);
            if (name.equals("room_master_table")) o.put("room", true);
            tables.put(new JSONObject().put("name", name).put("type", c.getString(0)).put("sql", c.getString(2)).put("columns", columns(db, name)));
          }
        }
        return o.put("tables", tables);
      });
    } catch (RuntimeException e) {  // encrypted, or not a database: the others are still told
      return o.put("error", Words.oneLine(e));
    }
  }

  private static JSONArray columns(SQLiteDatabase db, String table) throws JSONException {
    JSONArray all = new JSONArray();
    // cid, name, type, notnull, dflt_value, pk
    try (Cursor c = db.rawQuery("PRAGMA table_info(" + DatabaseUtils.sqlEscapeString(table) + ")", null)) {
      while (c.moveToNext()) {
        JSONObject column = new JSONObject().put("name", c.getString(1)).put("type", c.getString(2)).put("notNull", c.getInt(3) != 0);
        if (!c.isNull(4)) column.put("default", c.getString(4));
        if (c.getInt(5) > 0) column.put("primaryKey", c.getInt(5));
        all.put(column);
      }
    } catch (RuntimeException e) {  // a view of a table that is gone, or of a function that the app adds
      return all;
    }
    return all;
  }

  private static JSONObject run(Database d, String sql, Object[] args, int limit, boolean write) throws JSONException {
    boolean reads = Sql.reads(sql);
    if (!reads && !write) throw new Words.Usage("error: this may change the database: `write` before it runs it");
    if (Sql.first(sql).matches("BEGIN|COMMIT|END|ROLLBACK|SAVEPOINT|RELEASE|ATTACH|DETACH")) {
      // It would hold the app's connection when this command is long over.
      throw new Words.Usage("error: each command is a transaction of its own: no BEGIN, COMMIT, SAVEPOINT or ATTACH");
    }
    if (!reads && d.live == null && (beside(d.file, "-wal") || beside(d.file, "-shm"))) {
      // Another SQLite in this process (Room's bundled driver, SQLCipher) does not see this one's locks, nor this one its.
      throw new Words.Usage("error: " + d.name + " has a -wal file and is not open through android.database.sqlite: the app may have it open with an SQLite of its own, so it is only read");
    }
    JSONObject o = new JSONObject().put("name", d.name).put("live", d.live != null);
    return with(d, !reads, db -> {
      int type = DatabaseUtils.getSqlStatementType(sql);
      if (reads || type == DatabaseUtils.STATEMENT_PRAGMA) {  // one that sets something answers with a row too
        // rawQuery would bind each argument as text.
        SQLiteDatabase.CursorFactory bound = (at, driver, table, query) -> {
          bind(query, args);
          return new SQLiteCursor(driver, table, query);
        };
        try (Cursor c = db.rawQueryWithFactory(bound, sql, null, null)) {
          return Words.rows(c, limit, o);
        }
      }
      if (type != DatabaseUtils.STATEMENT_UPDATE) {
        try (SQLiteStatement s = db.compileStatement(sql)) {
          bind(s, args);
          s.execute();
        }
        return o;
      }
      // In a transaction, so that last_insert_rowid() is asked on the connection that did it.
      db.beginTransactionNonExclusive();
      try (SQLiteStatement s = db.compileStatement(sql)) {
        bind(s, args);
        int changes = s.executeUpdateDelete();
        o.put("changes", changes);
        if (changes > 0 && Sql.first(sql).matches("INSERT|REPLACE")) o.put("lastInsertRowId", DatabaseUtils.longForQuery(db, "SELECT last_insert_rowid()", null));
        db.setTransactionSuccessful();
      } finally {
        db.endTransaction();
      }
      return o;
    });
  }

  /** A number stays a number, `{"base64":...}` is a blob, true and false are 1 and 0. */
  private static Object[] args(String json) {
    try {
      JSONArray given = new JSONArray(json);
      Object[] args = new Object[given.length()];
      for (int i = 0; i < args.length; i++) {
        Object v = given.get(i);
        args[i] = v == JSONObject.NULL ? null : v instanceof Boolean b ? (Object) (b ? 1L : 0L) : v instanceof Integer n ? (Object) n.longValue()
            : v instanceof JSONObject o ? Base64.getDecoder().decode(o.getString("base64")) : v;
      }
      return args;
    } catch (JSONException | IllegalArgumentException e) {
      throw new Words.Usage(USAGE);
    }
  }

  private static void bind(SQLiteProgram to, Object[] args) {
    for (int i = 0; i < args.length; i++) DatabaseUtils.bindObjectToProgram(to, i + 1, args[i]);
  }
}
