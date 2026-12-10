package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.Path;
import org.junit.Test;

/**
 * On the bionic route the app's {@code nativeLibraryDir} holds its own libraries, as a device's
 * does, linked to the readied copies (Unity's libmain opens libunity.so there by its full path);
 * the stand-ins are not the APK's and stay out.
 */
public class BionicLibraryDirTest {

  @Test
  public void theApksLibrariesAreLinkedAndTheStandInsAreNot() throws Exception {
    Path readied = Files.createTempDirectory("bionic");
    Path lib = Files.createTempDirectory("lib");
    Files.writeString(readied.resolve("libunity.so"), "engine");
    Files.writeString(readied.resolve("libmain.so"), "loader");
    Files.writeString(readied.resolve("libEGL.so"), "stand-in");
    Files.writeString(readied.resolve("libc.so"), "stand-in");
    // A link left by an earlier launch, to a directory since replaced.
    Files.createSymbolicLink(lib.resolve("libunity.so"), Path.of("/nonexistent/libunity.so"));

    SoLoaderHost.linkBionicLibraries(lib.toFile(), readied.toString());

    assertTrue(Files.isSymbolicLink(lib.resolve("libunity.so")));
    assertEquals("engine", Files.readString(lib.resolve("libunity.so")));
    assertEquals("loader", Files.readString(lib.resolve("libmain.so")));
    assertFalse(new File(lib.toFile(), "libEGL.so").exists());
    assertFalse(new File(lib.toFile(), "libc.so").exists());
  }

  @Test
  public void offTheRouteNothingIsLinked() throws Exception {
    Path lib = Files.createTempDirectory("lib");
    SoLoaderHost.linkBionicLibraries(lib.toFile(), "");
    try (var entries = Files.list(lib)) {
      assertEquals(0, entries.count());
    }
  }
}
