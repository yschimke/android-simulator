package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.io.IOException;
import java.net.URL;
import java.net.URLClassLoader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.List;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class PooledLaunchTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @After
  public void clear() {
    System.clearProperty(PooledLaunch.INDEX_PROPERTY);
  }

  @Test
  public void theShippedIndexNamesTheFrameworksClassesAndNoAppsLibraries() {
    List<String> index = PooledLaunch.index();
    assertTrue(index.size() > 1000);
    assertTrue(index.contains("android.app.Activity"));
    assertTrue(index.contains("android.view.View"));
    for (String name : index) {
      assertTrue(name, !name.startsWith("androidx.") && !name.startsWith("kotlin."));
    }
  }

  @Test
  public void anIndexFileSkipsCommentsAndBlankLinesAndNoneTurnsItOff() throws IOException {
    File file = temp.newFile("index.txt");
    Files.writeString(file.toPath(), "# header\n\njava.lang.String\n  java.util.List  \n");
    System.setProperty(PooledLaunch.INDEX_PROPERTY, file.getPath());
    assertEquals(List.of("java.lang.String", "java.util.List"), PooledLaunch.index());
    System.setProperty(PooledLaunch.INDEX_PROPERTY, "none");
    assertEquals(List.of(), PooledLaunch.index());
  }

  @Test
  public void preloadCountsWhatTheLoaderHasAndSkipsTheRest() throws IOException {
    try (URLClassLoader loader = new URLClassLoader(new URL[0], getClass().getClassLoader())) {
      int loaded =
          PooledLaunch.preload(
              loader,
              PooledLaunch.names(
                  new ByteArrayInputStream(
                      "java.lang.String\nno.such.Clazz\njava.util.ArrayList\n"
                          .getBytes(StandardCharsets.UTF_8))));
      assertEquals(2, loaded);
    }
  }

  @Test
  public void aNativeLibraryIsFoundOnThePathAsItIsNowNotAsTheJvmStarted() throws IOException {
    File empty = temp.newFolder("empty");
    File natives = temp.newFolder("natives");
    File library = new File(natives, System.mapLibraryName("rive-android"));
    Files.write(library.toPath(), new byte[] {0});
    String path = empty.getPath() + File.pathSeparator + natives.getPath();
    assertEquals(
        library.getAbsolutePath(), SimulatorSandboxClassLoader.libraryIn(path, "rive-android"));
    assertNull(SimulatorSandboxClassLoader.libraryIn(empty.getPath(), "rive-android"));
  }
}
