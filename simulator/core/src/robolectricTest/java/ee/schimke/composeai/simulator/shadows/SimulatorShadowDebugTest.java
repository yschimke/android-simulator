package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.os.Debug;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/** {@code Debug.dumpHprofData} writes an HPROF heap dump, which LeakCanary's Shark reads. */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = {SimulatorShadowDebug.class})
public class SimulatorShadowDebugTest {

  @Test
  public void writesAnHprofFileWhereverAsked() throws IOException {
    // A name without .hprof, over a file already there: HotSpot refuses both, ART takes either.
    File dir = new File(RuntimeEnvironment.getApplication().getCacheDir(), "dumps");
    File dump = new File(dir, "leak.dump");
    dir.mkdirs();
    Files.writeString(dump.toPath(), "stale");
    try {
      Debug.dumpHprofData(dump.getPath());
      byte[] header = new byte[18];
      try (FileInputStream in = new FileInputStream(dump)) {
        assertEquals(header.length, in.read(header));
      }
      assertEquals("JAVA PROFILE 1.0.2", new String(header, StandardCharsets.US_ASCII));
      assertTrue("a whole heap, not a header", dump.length() > 1_000_000);
      String[] left = dir.list();
      assertEquals("no temporary .hprof left behind", 1, left == null ? 0 : left.length);
    } finally {
      dump.delete();
    }
  }
}
