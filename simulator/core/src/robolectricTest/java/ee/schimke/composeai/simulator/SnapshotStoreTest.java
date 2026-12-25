package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import java.io.File;
import java.nio.charset.StandardCharsets;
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

@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35)
public class SnapshotStoreTest {

  private Application app;
  private File root;

  @BeforeEach
  public void setUp() throws Exception {
    app = RuntimeEnvironment.getApplication();
    root = Files.createTempDirectory("snapshots").toFile();
    System.setProperty(SnapshotStore.DIR_PROPERTY, root.getPath());
  }

  @AfterEach
  public void tearDown() {
    System.clearProperty(SnapshotStore.DIR_PROPERTY);
    System.clearProperty(SnapshotStore.STATE_PROPERTY);
  }

  /** Stands in for snapshotData: one file in data/. */
  private static SnapshotStore.Saver writing(String text) {
    return to -> {
      File data = new File(to, "data/files");
      data.mkdirs();
      Files.write(new File(data, "note.txt").toPath(), text.getBytes(StandardCharsets.UTF_8));
      return new JSONObject().put("files", 1);
    };
  }

  @Test
  public void savesUnderThePackageWithTheVersionAndTheState() throws Exception {
    System.setProperty(SnapshotStore.STATE_PROPERTY, "{\"battery\":{\"level\":9}}");
    JSONObject saved = SnapshotStore.save(app, "onboarded", false, writing("one"));

    File dir = new File(new File(root, app.getPackageName()), "onboarded");
    assertEquals(dir.getAbsolutePath(), saved.getString("path"));
    assertEquals(1, saved.getInt("files"));
    assertTrue(saved.getBoolean("state"));
    assertTrue(new File(dir, "data/files/note.txt").isFile());
    JSONObject meta = SnapshotStore.readMeta(dir);
    assertNotNull(meta);
    assertEquals("onboarded", meta.getString("name"));
    assertEquals(app.getPackageName(), meta.getString("package"));
    assertTrue(meta.has("versionCode"));
    assertEquals(
        "{\"battery\":{\"level\":9}}",
        new String(Files.readAllBytes(new File(dir, SnapshotStore.STATE).toPath())));
    // Nothing of the staging directory is left beside it.
    assertEquals(1, dir.getParentFile().list().length);
  }

  @Test
  public void overwritingNeedsTheFlag() throws Exception {
    SnapshotStore.save(app, "a", false, writing("one"));
    assertThrows(
        IllegalArgumentException.class, () -> SnapshotStore.save(app, "a", false, writing("two")));
    SnapshotStore.save(app, "a", true, writing("two"));
    File note = new File(root, app.getPackageName() + "/a/data/files/note.txt");
    assertEquals("two", new String(Files.readAllBytes(note.toPath()), StandardCharsets.UTF_8));
  }

  @Test
  public void aFailedSaveKeepsThePreviousSnapshot() throws Exception {
    SnapshotStore.save(app, "a", false, writing("one"));
    assertThrows(
        IllegalStateException.class,
        () ->
            SnapshotStore.save(
                app,
                "a",
                true,
                to -> {
                  throw new IllegalStateException("disk full");
                }));
    File parent = new File(root, app.getPackageName());
    assertEquals(1, parent.list().length);
    assertTrue(new File(parent, "a/data/files/note.txt").isFile());
  }

  @Test
  public void listsAndDeletes() throws Exception {
    SnapshotStore.save(app, "b", false, writing("x"));
    SnapshotStore.save(app, "a", false, writing("x"));
    new File(root, "com.other/c").mkdirs();

    JSONArray mine = SnapshotStore.list(app, false).getJSONArray("snapshots");
    assertEquals(2, mine.length());
    assertEquals("a", mine.getJSONObject(0).getString("name"));
    assertTrue(mine.getJSONObject(0).getBoolean("sameVersion"));
    assertFalse(mine.getJSONObject(0).getBoolean("state"));
    assertEquals(3, SnapshotStore.list(app, true).getJSONArray("snapshots").length());

    assertEquals("a", SnapshotStore.delete(app, "a").getString("deleted"));
    assertEquals(1, SnapshotStore.list(app, false).getJSONArray("snapshots").length());
    assertThrows(IllegalArgumentException.class, () -> SnapshotStore.delete(app, "a"));
  }

  @Test
  public void namesStayInsideTheStore() {
    for (String bad : new String[] {"", "../x", "a/b", ".hidden", "with space"}) {
      assertThrows(bad, IllegalArgumentException.class, () -> SnapshotStore.checkName(bad));
    }
    assertEquals("v1.2_ok-name", SnapshotStore.checkName("v1.2_ok-name"));
  }

  @Test
  public void warnsWhenAnotherVersionSavedIt() throws Exception {
    SnapshotStore.save(app, "a", false, writing("x"));
    File dir = new File(root, app.getPackageName() + "/a");
    assertNull(SnapshotStore.checkVersion(app, dir));

    JSONObject meta = SnapshotStore.readMeta(dir).put("versionCode", 12345);
    Files.write(new File(dir, SnapshotStore.META).toPath(), meta.toString().getBytes());
    String warning = SnapshotStore.checkVersion(app, dir);
    assertNotNull(warning);
    assertTrue(warning, warning.contains("versionCode 12345"));
    // A snapshotData directory with no snapshot.json restores without a word.
    assertNull(SnapshotStore.checkVersion(app, root));
  }
}
