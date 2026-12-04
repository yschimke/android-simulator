package ee.schimke.composeai.simulator.shadows;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertTrue;

import android.os.StatFs;
import java.io.File;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadows.ShadowStatFs;

/**
 * {@code StatFs} of a path no one registered reports the host filesystem's figures, as a device
 * reports its own; a registered path keeps what it was given.
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34, shadows = {SimulatorShadowStatFs.class})
public class SimulatorShadowStatFsTest {

  @Test
  public void anUnregisteredDirectoryReportsItsHostFilesystem() {
    File dir = RuntimeEnvironment.getApplication().getFilesDir();
    // Free space moves as anything on the host writes (in CI, the rest of the build), so the
    // StatFs's figure is checked against the host's just before and just after it was taken.
    long before = dir.getUsableSpace();
    StatFs stat = new StatFs(dir.getPath());
    long after = dir.getUsableSpace();
    long block = stat.getBlockSizeLong();
    assertTrue("the host has room", after > 0);
    assertTrue("available bytes are reported", stat.getAvailableBytes() > 0);
    assertEquals(dir.getTotalSpace() / block, stat.getBlockCountLong());
    long available = stat.getAvailableBlocksLong();
    assertTrue(
        available + " blocks free, the host had " + before / block + " then " + after / block,
        available >= Math.min(before, after) / block
            && available <= Math.max(before, after) / block);
  }

  @Test
  public void aPathRegisteredAfterItWasStatedReportsItsRegisteredFigures() {
    File dir = new File(RuntimeEnvironment.getApplication().getCacheDir(), "filled");
    dir.mkdirs();
    assertTrue(new StatFs(dir.getPath()).getAvailableBytes() > 0);
    // A test fills the disk after the app first looked: the app's next look sees it full.
    ShadowStatFs.registerStats(dir, 100, 0, 0);
    StatFs stat = new StatFs(dir.getPath());
    assertEquals(100, stat.getBlockCountLong());
    assertEquals(0, stat.getAvailableBytes());
    stat.restat(dir.getPath());
    assertEquals(0, stat.getAvailableBytes());
  }

  @Test
  public void aRegisteredPathKeepsItsFigures() {
    File dir = new File(RuntimeEnvironment.getApplication().getCacheDir(), "full");
    dir.mkdirs();
    ShadowStatFs.registerStats(dir, 100, 0, 0);
    StatFs stat = new StatFs(dir.getPath());
    assertEquals(100, stat.getBlockCountLong());
    assertEquals(0, stat.getAvailableBytes());
  }
}
