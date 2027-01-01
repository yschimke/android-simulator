package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.net.URL;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class OverlayDirsTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void aClassAddedAfterTheLaunchIsReadFromTheFirstDirectoryThatHasIt() throws Exception {
    Path apk = temp.newFile("app.apk").toPath();
    Path first = temp.newFolder("first").toPath();
    Path second = temp.newFolder("second").toPath();
    OverlayDirs overlays = OverlayDirs.of(new URL[] {url(apk), url(first), url(second), null});
    assertNull(overlays.read("app/Screen.class"));

    Files.createDirectories(second.resolve("app"));
    Files.write(second.resolve("app/Screen.class"), new byte[] {2});
    assertArrayEquals(new byte[] {2}, overlays.read("app/Screen.class"));

    Files.createDirectories(first.resolve("app"));
    Files.write(first.resolve("app/Screen.class"), new byte[] {1});
    assertArrayEquals(new byte[] {1}, overlays.read("app/Screen.class"));
    assertNull(overlays.read("app/Other.class"));
  }

  @Test
  public void aClassPathOfFilesAloneHasNoOverlay() throws Exception {
    Path apk = temp.newFile("app.apk").toPath();
    assertEquals(OverlayDirs.NONE, OverlayDirs.of(new URL[] {url(apk)}));
  }

  private static URL url(Path path) throws Exception {
    return path.toUri().toURL();
  }
}
