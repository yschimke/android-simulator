package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.database.sqlite.SQLiteDatabase;
import android.database.sqlite.SQLiteOpenHelper;
import ee.schimke.composeai.simulator.inspect.DatabaseInspector;
import ee.schimke.composeai.simulator.inspect.PrefsInspector;
import ee.schimke.composeai.simulator.inspect.RoomTrackers;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowLinux;
import java.io.File;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.SQLiteMode;

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowLinux.class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
public class DatabaseInspectorTest {

  private Application app;
  private SQLiteOpenHelper helper;

  /** A stand-in for Room's InvalidationTracker: counts refreshes. */
  public static final class Tracker {
    public int refreshes;

    public void refreshVersionsAsync() {
      refreshes++;
    }
  }

  @BeforeEach
  public void open() {
    app = RuntimeEnvironment.getApplication();
    helper =
        new SQLiteOpenHelper(app, "app.db", null, 3) {
          @Override
          public void onCreate(SQLiteDatabase db) {
            db.execSQL("CREATE TABLE item (id INTEGER PRIMARY KEY, name TEXT NOT NULL, price REAL,"
                + " photo BLOB)");
            db.execSQL("INSERT INTO item (name, price) VALUES ('tea', 2.5), ('cake', NULL)");
          }

          @Override
          public void onUpgrade(SQLiteDatabase db, int oldVersion, int newVersion) {}
        };
    helper.getWritableDatabase().enableWriteAheadLogging();
  }

  @AfterEach
  public void close() {
    helper.close();
  }

  private JSONObject db(String json) throws Exception {
    return DatabaseInspector.command(app, new JSONObject(json));
  }

  @Test
  public void listsOpenAndOnDiskDatabasesWithTheirSchemas() throws Exception {
    SQLiteDatabase memory = SQLiteDatabase.create(null);
    memory.execSQL("CREATE TABLE scratch (x)");
    File closed = app.getDatabasePath("closed.db");
    SQLiteDatabase other = SQLiteDatabase.openOrCreateDatabase(closed, null);
    other.execSQL("CREATE TABLE t (a)");
    other.close();
    try {
      JSONArray databases = db("{}").getJSONArray("databases");
      JSONObject app = find(databases, "app.db");
      assertTrue(app.getBoolean("open"));
      assertEquals(3, app.getInt("version"));
      JSONObject item = find(app.getJSONArray("tables"), "item");
      JSONArray columns = item.getJSONArray("columns");
      assertEquals("id", columns.getJSONObject(0).getString("name"));
      assertEquals(1, columns.getJSONObject(0).getInt("primaryKey"));
      assertTrue(columns.getJSONObject(1).getBoolean("notNull"));
      assertTrue(find(app.getJSONArray("tables"), "android_metadata").getBoolean("internal"));

      // Another test's in-memory databases may still be open in this JVM: one of them is ours.
      boolean scratch = false;
      for (int i = 0; i < databases.length(); i++) {
        JSONObject entry = databases.getJSONObject(i);
        if (!entry.optBoolean("inMemory")) continue;
        assertTrue(entry.getString("name").startsWith(":memory:"));
        JSONArray tables = entry.getJSONArray("tables");
        for (int t = 0; t < tables.length(); t++) {
          scratch |= tables.getJSONObject(t).getString("name").equals("scratch");
        }
      }
      assertTrue(scratch);

      JSONObject onDisk = find(databases, "closed.db");
      assertFalse(onDisk.getBoolean("open"));
      find(onDisk.getJSONArray("tables"), "t");
      for (int i = 0; i < databases.length(); i++) {
        assertFalse(databases.getJSONObject(i).getString("name").endsWith("-wal"));
      }
    } finally {
      memory.close();
    }
  }

  @Test
  public void queriesTheLiveConnectionWithTypedValuesAndALimit() throws Exception {
    // Not yet checkpointed: the rows are in the WAL, which the live connection sees.
    helper.getWritableDatabase().execSQL("INSERT INTO item (name, photo) VALUES ('scone', x'0102')");
    JSONObject result =
        db("{\"name\":\"app.db\",\"sql\":\"SELECT id, name, price, photo FROM item WHERE id > ?"
            + " ORDER BY id\",\"args\":[0],\"limit\":2}");
    assertTrue(result.getBoolean("live"));
    assertEquals(
        new JSONArray("[\"id\",\"name\",\"price\",\"photo\"]").toString(),
        result.getJSONArray("columns").toString());
    JSONArray rows = result.getJSONArray("rows");
    assertEquals(2, rows.length());
    assertEquals(1L, rows.getJSONArray(0).getLong(0));
    assertEquals(2.5, rows.getJSONArray(0).getDouble(2), 0.0);
    assertTrue(rows.getJSONArray(1).isNull(2));
    assertTrue(result.getBoolean("truncated"));

    // A PRAGMA that sets or acts answers with rows, read through a cursor.
    JSONObject journal =
        db("{\"name\":\"app.db\",\"sql\":\"PRAGMA journal_mode = WAL\",\"write\":true}");
    assertEquals("wal", journal.getJSONArray("rows").getJSONArray(0).getString(0));
    assertEquals(
        3,
        db("{\"name\":\"app.db\",\"sql\":\"PRAGMA wal_checkpoint\",\"write\":true}")
            .getJSONArray("rows")
            .getJSONArray(0)
            .length());

    // VACUUM refuses a transaction: it runs on its own.
    assertTrue(
        db("{\"name\":\"app.db\",\"sql\":\"VACUUM\",\"write\":true}").getBoolean("live"));

    // A number binds as a number: an aggregate has no affinity to turn text into one.
    JSONObject count =
        db("{\"name\":\"app.db\",\"sql\":\"SELECT COUNT(*) FROM item HAVING COUNT(*) > ?\","
            + "\"args\":[2]}");
    assertEquals(3L, count.getJSONArray("rows").getJSONArray(0).getLong(0));
    JSONObject typed =
        db("{\"name\":\"app.db\",\"sql\":\"SELECT typeof(?), typeof(?), typeof(?), typeof(?)\","
            + "\"args\":[1.5,true,{\"base64\":\"AQI=\"},\"x\"]}");
    assertEquals(
        "[\"real\",\"integer\",\"blob\",\"text\"]",
        typed.getJSONArray("rows").getJSONArray(0).toString());

    // A JSON null binds as SQL NULL in a read, as in a write.
    JSONObject nulls =
        db("{\"name\":\"app.db\",\"sql\":\"SELECT ? IS NULL, ?\",\"args\":[null,\"x\"]}");
    assertEquals(1L, nulls.getJSONArray("rows").getJSONArray(0).getLong(0));
    assertEquals("x", nulls.getJSONArray("rows").getJSONArray(0).getString(1));

    JSONObject blob =
        db("{\"name\":\"/data/data/x/databases/app.db\",\"sql\":\"SELECT photo FROM item WHERE"
            + " name = 'scone'\"}");
    assertEquals(
        "AQI=", blob.getJSONArray("rows").getJSONArray(0).getJSONObject(0).getString("base64"));
  }

  @Test
  public void writesNeedTheFlagAndRefreshRoomsTrackers() throws Exception {
    assertThrows(
        IllegalArgumentException.class,
        () -> db("{\"name\":\"app.db\",\"sql\":\"DELETE FROM item\"}"));
    Tracker tracker = new Tracker();
    RoomTrackers.track(tracker);
    JSONObject result =
        db("{\"name\":\"app.db\",\"sql\":\"UPDATE item SET price = ? WHERE name = ?\","
            + "\"args\":[3,\"cake\"],\"write\":true}");
    assertEquals(1, result.getLong("changes"));
    assertTrue(result.getInt("invalidated") >= 1);
    assertEquals(1, tracker.refreshes);
    // The app's own connection sees it at once.
    try (var c =
        helper.getReadableDatabase().rawQuery("SELECT price FROM item WHERE name = 'cake'", null)) {
      assertTrue(c.moveToFirst());
      assertEquals(3.0, c.getDouble(0), 0.0);
    }
  }

  @Test
  public void aPragmaThatSetsAValueIsAWrite() throws Exception {
    assertTrue(DatabaseInspector.readsOnly("PRAGMA user_version"));
    assertTrue(DatabaseInspector.readsOnly("pragma main.table_info(item)"));
    assertTrue(DatabaseInspector.readsOnly("PRAGMA index_list('item')"));
    assertFalse(DatabaseInspector.readsOnly("PRAGMA user_version = 4"));
    assertFalse(DatabaseInspector.readsOnly("PRAGMA user_version(123)"));
    assertFalse(DatabaseInspector.readsOnly("PRAGMA main.journal_mode(DELETE)"));
    assertFalse(DatabaseInspector.readsOnly("PRAGMA user_version /* note */ = 123"));
    assertFalse(DatabaseInspector.readsOnly("PRAGMA incremental_vacuum"));
    assertFalse(DatabaseInspector.readsOnly("pragma main.WAL_CHECKPOINT;"));
    assertFalse(DatabaseInspector.readsOnly("PRAGMA optimize"));
    assertFalse(DatabaseInspector.readsOnly("PRAGMA user_version -- x\n = 123"));
    assertFalse(DatabaseInspector.readsOnly("PRAGMA user_version; DELETE FROM item"));
    assertTrue(DatabaseInspector.readsOnly("PRAGMA /* which */ user_version;"));
    assertTrue(DatabaseInspector.readsOnly("PRAGMA \"main\".table_info(\"item\")"));
    assertThrows(
        IllegalArgumentException.class,
        () -> db("{\"name\":\"app.db\",\"sql\":\"PRAGMA user_version(123)\"}"));
    assertEquals(
        3L,
        db("{\"name\":\"app.db\",\"sql\":\"PRAGMA user_version\"}")
            .getJSONArray("rows")
            .getJSONArray(0)
            .getLong(0));
  }

  @Test
  public void aClosedFileIsReadOnlyAndPrintsAsSqlite3Does() throws Exception {
    File file = app.getDatabasePath("closed.db");
    SQLiteDatabase other = SQLiteDatabase.openOrCreateDatabase(file, null);
    other.execSQL("CREATE TABLE t (a, b)");
    other.execSQL("INSERT INTO t VALUES (1, NULL), (2, 'x')");
    other.close();
    JSONObject result =
        db("{\"name\":\"databases/closed.db\",\"sql\":\"SELECT * FROM t\",\"format\":\"sqlite3\"}");
    assertFalse(result.getBoolean("live"));
    assertEquals("1|\n2|x\n", result.getString("output"));
    assertEquals(
        "t\n",
        db("{\"name\":\"closed.db\",\"format\":\"sqlite3\",\"dot\":\"tables\"}")
            .getString("output")
            .replace("android_metadata  ", ""));
    assertThrows(
        RuntimeException.class,
        () -> db("{\"name\":\"closed.db\",\"sql\":\"DELETE FROM t\",\"write\":false}"));
  }

  @Test
  public void decodesPreferencesDataStores() throws Exception {
    File dir = new File(app.getFilesDir(), "datastore");
    dir.mkdirs();
    // PreferencesMap { preferences: { "dark": Value { boolean: true } } }
    byte[] value = {0x08, 0x01};
    byte[] entry =
        concat(new byte[] {0x0a, 4}, "dark".getBytes(), new byte[] {0x12, (byte) value.length}, value);
    byte[] map = concat(new byte[] {0x0a, (byte) entry.length}, entry);
    Files.write(new File(dir, "settings.preferences_pb").toPath(), map);
    JSONObject result = PrefsInspector.datastore(app, new JSONObject());
    JSONObject dark = result.getJSONObject("dataStores").getJSONObject("settings").getJSONObject("dark");
    assertEquals("boolean", dark.getString("type"));
    assertTrue(dark.getBoolean("value"));
  }

  private static byte[] concat(byte[]... parts) {
    int size = 0;
    for (byte[] p : parts) size += p.length;
    byte[] out = new byte[size];
    int at = 0;
    for (byte[] p : parts) {
      System.arraycopy(p, 0, out, at, p.length);
      at += p.length;
    }
    return out;
  }

  private static JSONObject find(JSONArray array, String name) throws Exception {
    for (int i = 0; i < array.length(); i++) {
      if (array.getJSONObject(i).getString("name").equals(name)) return array.getJSONObject(i);
    }
    throw new AssertionError(name + " not in " + array);
  }
}
