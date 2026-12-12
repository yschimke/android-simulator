package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.MessageDigest;
import java.util.HashMap;
import java.util.Map;
import org.junit.Test;

/**
 * {@code ApkClassConverter.version} names the converter's output, which every cached conversion is
 * keyed by: a change to the converter must decide whether it changes that output.
 */
public class ApkClassConverterVersionTest {

  private static final String RESOURCE = "ApkClassConverter.version";
  private static final File SOURCE =
      new File("src/main/java/ee/schimke/composeai/simulator/ApkClassConverter.java");

  private static Map<String, String> versionFile() throws Exception {
    Map<String, String> values = new HashMap<>();
    try (InputStream in = ApkClassConverter.class.getResourceAsStream(RESOURCE)) {
      assertNotNull("simulator-core ships " + RESOURCE, in);
      for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\n")) {
        String trimmed = line.trim();
        if (trimmed.isEmpty() || trimmed.startsWith("#")) continue;
        int eq = trimmed.indexOf('=');
        values.put(trimmed.substring(0, eq).trim(), trimmed.substring(eq + 1).trim());
      }
    }
    return values;
  }

  @Test
  public void theVersionFileNamesAVersion() throws Exception {
    String version = versionFile().get("version");
    assertNotNull("version=", version);
    assertTrue("version is a positive number: " + version, Integer.parseInt(version) > 0);
  }

  @Test
  public void aChangedConverterDecidesWhetherItsOutputChanged() throws Exception {
    assertTrue("run from simulator/core: " + SOURCE.getAbsolutePath(), SOURCE.isFile());
    // Line endings normalized, so a Windows checkout hashes as the repository does.
    byte[] text =
        new String(Files.readAllBytes(SOURCE.toPath()), StandardCharsets.UTF_8)
            .replace("\r\n", "\n")
            .getBytes(StandardCharsets.UTF_8);
    StringBuilder hex = new StringBuilder();
    for (byte b : MessageDigest.getInstance("SHA-256").digest(text)) {
      hex.append(String.format("%02x", b));
    }
    assertEquals(
        "ApkClassConverter.java changed. In"
            + " simulator/core/src/main/resources/ee/schimke/composeai/simulator/"
            + RESOURCE
            + ": if the change alters what the converter writes, bump version= (every APK is"
            + " converted again, once); in either case set source= to this hash",
        hex.toString(),
        versionFile().get("source"));
  }
}
