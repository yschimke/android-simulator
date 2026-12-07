package ee.schimke.composeai.hostnatives;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;

import android.database.Cursor;
import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import net.zetetic.database.sqlcipher.SQLiteDatabase;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * The host libsqlcipher in Robolectric, through the sqlcipher-android release the recipe is built
 * from, as Element X opens its session database: {@code System.loadLibrary("sqlcipher")}, whose
 * {@code JNI_OnLoad} registers every native method of its classes (a release with other natives
 * fails there), then an encrypted database written, read back, and refused under another key.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, manifest = Config.NONE)
public class SqlCipherTest {
  @Test
  public void writesAnEncryptedDatabaseAndReadsItBack() throws Exception {
    System.loadLibrary("sqlcipher");
    File file = new File(RuntimeEnvironment.getApplication().getFilesDir(), "secret.db");

    SQLiteDatabase db = SQLiteDatabase.openOrCreateDatabase(file, "passphrase", null, null);
    try (Cursor provider = db.rawQuery("PRAGMA cipher_provider", null)) {
      provider.moveToFirst();
      // The published AAR's provider: no OpenSSL.
      assertEquals("libtomcrypt", provider.getString(0));
    }
    db.execSQL("CREATE TABLE notes(text TEXT)");
    db.execSQL("INSERT INTO notes VALUES (?)", new Object[] {"hello"});
    db.close();

    // Encrypted on disk: no plain SQLite header, and not the text.
    byte[] bytes = Files.readAllBytes(file.toPath());
    String raw = new String(bytes, StandardCharsets.ISO_8859_1);
    assertFalse(raw.startsWith("SQLite format 3"));
    assertFalse(raw.contains("hello"));

    SQLiteDatabase again = SQLiteDatabase.openOrCreateDatabase(file, "passphrase", null, null);
    try (Cursor c = again.rawQuery("SELECT text FROM notes", null)) {
      c.moveToFirst();
      assertEquals("hello", c.getString(0));
    }
    again.close();

    assertThrows(
        Exception.class,
        () -> {
          SQLiteDatabase wrong = SQLiteDatabase.openOrCreateDatabase(file, "other", null, null);
          try (Cursor c = wrong.rawQuery("SELECT count(*) FROM sqlite_master", null)) {
            c.moveToFirst();
          } finally {
            wrong.close();
          }
        });
  }
}
