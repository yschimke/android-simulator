package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.util.HashMap;
import java.util.List;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public final class SystemFontAliasesTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void offlineModeWithEmptyCacheSkipsWithoutError() throws IOException {
    File cacheDir = temp.newFolder("empty-cache");
    assertNull(
        SystemFontAliases.resolveCachedOrDownload(
            cacheDir, "google-sans-flex", "Google Sans Flex", 400, true));
    assertTrue(SystemFontAliases.seed(new HashMap<>(), cacheDir, true).isEmpty());
  }

  @Test
  public void offlineModeReturnsPreCachedTtf() throws IOException {
    File cacheDir = temp.newFolder("warm-cache");
    File cached = new File(cacheDir, "google-sans-flex-600.ttf");
    Files.write(cached.toPath(), new byte[2048]);

    File resolved =
        SystemFontAliases.resolveCachedOrDownload(
            cacheDir, "google-sans-flex", "Google Sans Flex", 600, true);
    assertEquals(cached, resolved);
  }

  @Test
  public void aWeightGoogleFontsHasNoTtfForIsNotAskedForAgain() throws IOException {
    File cacheDir = temp.newFolder("unavailable");
    File marker = SystemFontAliases.unavailableMarker(cacheDir, "roboto-flex", 600);
    Files.write(marker.toPath(), new byte[0]);

    // Online, but the marker answers first: no request, no font.
    assertNull(
        SystemFontAliases.resolveCachedOrDownload(
            cacheDir, "roboto-flex", "Roboto Flex", 600, false));
    assertTrue(marker.isFile());
  }

  @Test
  public void aCachedTtfWinsOverAnOldMarker() throws IOException {
    File cacheDir = temp.newFolder("cached-and-marked");
    File cached = new File(cacheDir, "roboto-flex-600.ttf");
    Files.write(cached.toPath(), new byte[2048]);
    Files.write(
        SystemFontAliases.unavailableMarker(cacheDir, "roboto-flex", 600).toPath(), new byte[0]);

    assertEquals(
        cached,
        SystemFontAliases.resolveCachedOrDownload(
            cacheDir, "roboto-flex", "Roboto Flex", 600, false));
  }

  @Test
  public void picksTheUprightVariableFileFromMetadata() {
    String metadata =
        "name: \"Roboto Flex\"\n"
            + "fonts {\n  filename: \"RobotoFlex-Italic[slnt,wght].ttf\"\n}\n"
            + "fonts {\n  filename: \"RobotoFlex[GRAD,opsz,slnt,wdth,wght].ttf\"\n}\n";
    assertEquals(
        "RobotoFlex[GRAD,opsz,slnt,wdth,wght].ttf", SystemFontAliases.variableFileName(metadata));
    assertNull(SystemFontAliases.variableFileName("fonts {\n  filename: \"Lobster-Regular.ttf\"\n}"));
  }

  @Test
  public void aVariableFontIsOneWithAnFvarTable() {
    assertTrue(SystemFontAliases.hasFvarTable(sfnt("head", "fvar", "glyf")));
    assertFalse(SystemFontAliases.hasFvarTable(sfnt("head", "glyf")));
    assertFalse(SystemFontAliases.hasFvarTable(new byte[] {0, 1, 0, 0, 0, 9}));
  }

  @Test
  public void offlineModeUsesACachedVariableFile() throws IOException {
    File cacheDir = temp.newFolder("variable-cache");
    File cached = new File(cacheDir, "roboto-flex-variable.ttf");
    Files.write(cached.toPath(), new byte[2048]);
    assertEquals(
        cached, SystemFontAliases.resolveVariable(cacheDir, "roboto-flex", "Roboto Flex", true));
    assertNull(
        SystemFontAliases.resolveVariable(cacheDir, "google-sans-flex", "Google Sans Flex", true));
  }

  @Test
  public void rateLimitsAndServerErrorsAreNotRememberedAsAMissingFont() {
    assertTrue(SystemFontAliases.transientStatus(429));
    assertTrue(SystemFontAliases.transientStatus(408));
    assertTrue(SystemFontAliases.transientStatus(503));
    assertFalse(SystemFontAliases.transientStatus(400));
    assertFalse(SystemFontAliases.transientStatus(404));
  }

  private static byte[] sfnt(String... tags) {
    byte[] bytes = new byte[12 + tags.length * 16];
    bytes[5] = (byte) tags.length;
    for (int i = 0; i < tags.length; i++) {
      byte[] tag = tags[i].getBytes(java.nio.charset.StandardCharsets.US_ASCII);
      System.arraycopy(tag, 0, bytes, 12 + i * 16, 4);
    }
    return bytes;
  }

  @Test
  public void defaultCacheDirHonoursSystemPropertyOverride() throws IOException {
    File custom = temp.newFolder("custom-fonts");
    String prev = System.getProperty(SystemFontAliases.CACHE_DIR_PROPERTY);
    try {
      System.setProperty(SystemFontAliases.CACHE_DIR_PROPERTY, custom.getAbsolutePath());
      assertEquals(custom, SystemFontAliases.defaultCacheDir());
    } finally {
      if (prev == null) System.clearProperty(SystemFontAliases.CACHE_DIR_PROPERTY);
      else System.setProperty(SystemFontAliases.CACHE_DIR_PROPERTY, prev);
    }
  }

  @Test
  public void alreadySeededAliasesArePreserved() throws IOException {
    File cacheDir = temp.newFolder("already-seeded");
    HashMap<String, android.graphics.Typeface> map = new HashMap<>();
    map.put("google-sans-flex", null);
    map.put("roboto-flex", null);

    List<String> seeded = SystemFontAliases.seed(map, cacheDir, true);
    assertEquals(List.of("google-sans-flex", "roboto-flex"), seeded);
  }
}
