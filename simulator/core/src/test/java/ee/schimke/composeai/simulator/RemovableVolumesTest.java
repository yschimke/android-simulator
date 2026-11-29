package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.io.File;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class RemovableVolumesTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @After
  public void reset() {
    RemovableVolumes.reset();
  }

  @Test
  public void aMountedVolumeIsARootOfDocumentIdsUntilUnmounted() throws Exception {
    File dir = new File(temp.getRoot(), "swim");
    RemovableVolumes.mount("1a2b-3c4d", "SWIM PRO", dir);
    assertTrue(dir.isDirectory());
    assertEquals("SWIM PRO", RemovableVolumes.byUuid("1A2B-3C4D").label);
    assertEquals("1A2B-3C4D", RemovableVolumes.containing(new File(dir, "Music/a.mp3")).uuid);

    assertEquals("1A2B-3C4D", DocumentIds.root("1A2B-3C4D:Music"));
    assertEquals("Music/a.mp3", DocumentIds.path("1A2B-3C4D:Music/a.mp3"));
    assertEquals("1A2B-3C4D:Music", DocumentIds.child("1A2B-3C4D:", "Music"));
    assertTrue(DocumentIds.isChild("1A2B-3C4D:", "1A2B-3C4D:Music/a.mp3"));
    assertEquals(false, DocumentIds.isChild("primary:", "1A2B-3C4D:Music"));

    RemovableVolumes.unmount("1A2B-3C4D");
    assertNull(RemovableVolumes.containing(new File(dir, "Music")));
    assertThrows(IllegalArgumentException.class, () -> DocumentIds.path("1A2B-3C4D:Music"));
  }

  @Test
  public void uuidsAreStableFatStyle() {
    String uuid = RemovableVolumes.uuidFor("SIM00000001");
    assertTrue(uuid, uuid.matches("[0-9A-F]{4}-[0-9A-F]{4}"));
    assertEquals(uuid, RemovableVolumes.uuidFor("SIM00000001"));
  }
}
