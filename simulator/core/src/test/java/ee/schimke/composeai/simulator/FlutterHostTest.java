package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.File;
import java.nio.file.Files;
import org.junit.Test;

public class FlutterHostTest {
  @Test
  public void anExtractedAssetIsKeptOnlyWhenItsBytesMatch() throws Exception {
    File file = File.createTempFile("kernel_blob", ".bin");
    try {
      byte[] kernel = new byte[200 * 1024 + 7];
      for (int i = 0; i < kernel.length; i++) kernel[i] = (byte) (i * 31);
      Files.write(file.toPath(), kernel);
      assertTrue(FlutterHost.sameContent(new ByteArrayInputStream(kernel), file));

      // An updated APK whose kernel kept its length: the extracted copy is stale.
      byte[] updated = kernel.clone();
      updated[150 * 1024] ^= 1;
      assertFalse(FlutterHost.sameContent(new ByteArrayInputStream(updated), file));
      byte[] shorter = java.util.Arrays.copyOf(kernel, 64 * 1024);
      assertFalse(FlutterHost.sameContent(new ByteArrayInputStream(shorter), file));
      assertFalse(FlutterHost.sameContent(new ByteArrayInputStream(new byte[0]), file));

      Files.write(file.toPath(), new byte[0]);
      assertTrue(FlutterHost.sameContent(new ByteArrayInputStream(new byte[0]), file));
    } finally {
      file.delete();
    }
  }
}
