package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import java.io.File;
import java.nio.file.Files;
import org.junit.After;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/** {@link GoogleFontsCache}: the host's font cache, as the simulator reads it. */
public class GoogleFontsCacheTest {
  @Rule public final TemporaryFolder tmp = new TemporaryFolder();

  private static final String SHA = "ab".repeat(32);

  @After
  public void reset() {
    System.clearProperty(GoogleFontsCache.PROPERTY);
  }

  @Test
  public void googleFontsApiNamesMapToItsCacheNames() {
    assertEquals("Lato_regular", GoogleFontsCache.cacheName("Lato-Regular"));
    assertEquals("Lato_italic", GoogleFontsCache.cacheName("Lato-Italic"));
    assertEquals("Open Sans_700italic", GoogleFontsCache.cacheName("Open Sans-BoldItalic"));
    assertEquals("Roboto Mono_100", GoogleFontsCache.cacheName("Roboto Mono-Thin"));
    assertEquals("Inter_600", GoogleFontsCache.cacheName("Inter-SemiBold"));
    assertEquals("Noto Sans-JP_800", GoogleFontsCache.cacheName("Noto Sans-JP-ExtraBold"));
    assertNull(GoogleFontsCache.cacheName("Lato"));
    assertNull(GoogleFontsCache.cacheName("Lato-Heavy"));
    assertNull(GoogleFontsCache.cacheName("../x-Regular"));
  }

  @Test
  public void aFailedFetchIsFilledFromTheCacheUnderGoogleFontsOwnName() throws Exception {
    File cache = tmp.newFolder("cache");
    byte[] font = {0, 1, 0, 0, 9, 9, 9, 9};
    new File(cache, "gstatic").mkdirs();
    Files.write(new File(cache, "gstatic/" + SHA + ".ttf").toPath(), font);
    System.setProperty(GoogleFontsCache.PROPERTY, cache.getAbsolutePath());
    File files = tmp.newFolder("files");
    // As google_fonts prints it.
    String message =
        "Error: google_fonts was unable to load font Open Sans-BoldItalic because the following"
            + " exception occurred:\nException: Failed to load font with url"
            + " https://fonts.gstatic.com/s/a/"
            + SHA
            + ".ttf: ClientException with SocketException: Failed host lookup";
    File placed = GoogleFontsCache.place(files, message);
    assertEquals(new File(files, "Open Sans_700italic_" + SHA + ".ttf"), placed);
    assertArrayEquals(font, Files.readAllBytes(placed.toPath()));
    assertNull(GoogleFontsCache.place(files, "I/flutter: unrelated"));
  }

  @Test
  public void namedFontsAreSeededIntoAFlutterAppBeforeItStarts() throws Exception {
    File cache = tmp.newFolder("cache");
    File gstatic = new File(cache, "gstatic");
    gstatic.mkdirs();
    byte[] font = {0, 1, 0, 0, 7};
    Files.write(new File(gstatic, SHA + ".ttf").toPath(), font);
    Files.write(new File(gstatic, SHA + ".name").toPath(), "Lobster_regular".getBytes());
    String other = "cd".repeat(32);
    // Named, but with no font: nothing to seed; a name google_fonts wouldn't print: skipped.
    Files.write(new File(gstatic, other + ".name").toPath(), "Lato_regular".getBytes());
    String bad = "ef".repeat(32);
    Files.write(new File(gstatic, bad + ".ttf").toPath(), font);
    Files.write(new File(gstatic, bad + ".name").toPath(), "../../x_regular".getBytes());
    System.setProperty(GoogleFontsCache.PROPERTY, cache.getAbsolutePath());
    File files = tmp.newFolder("files");
    assertEquals(1, GoogleFontsCache.seedFlutter(files));
    assertArrayEquals(
        font, Files.readAllBytes(new File(files, "Lobster_regular_" + SHA + ".ttf").toPath()));
    assertEquals(1, files.list((d, n) -> n.endsWith(".ttf")).length);
  }

  @Test
  public void withNoCacheOrNoChannelNothingIsWaitedFor() throws Exception {
    long start = System.nanoTime();
    assertNull(GoogleFontsCache.play("Lato", 400, false, 5_000));
    System.setProperty(GoogleFontsCache.PROPERTY, tmp.newFolder("empty").getAbsolutePath());
    assertNull(GoogleFontsCache.gstatic(SHA, "Lato_regular", 5_000));
    assertNull("not a family name", GoogleFontsCache.play("../etc", 400, false, 5_000));
    assertEquals(0, (System.nanoTime() - start) / 1_000_000_000L);
  }

  @Test
  public void aCachedFontIsFoundAtOnce() throws Exception {
    File cache = tmp.newFolder("cache");
    new File(cache, "play").mkdirs();
    File kept = new File(cache, "play/open-sans-700i.ttf");
    Files.write(kept.toPath(), new byte[] {0, 1, 0, 0});
    System.setProperty(GoogleFontsCache.PROPERTY, cache.getAbsolutePath());
    assertEquals(kept, GoogleFontsCache.play("Open Sans", 700, true, 0));
  }
}
