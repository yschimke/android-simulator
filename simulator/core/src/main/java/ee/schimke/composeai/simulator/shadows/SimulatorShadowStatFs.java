package ee.schimke.composeai.simulator.shadows;

import java.io.File;
import java.util.Map;
import java.util.TreeMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowStatFs;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code StatFs}, but a path no one registered figures for reports the host
 * filesystem it lives on, as a device reports its own. Robolectric's reports such a path as empty
 * (no blocks, none free), which is right for a unit test that registers what it needs and wrong for
 * an app: Google Calculator found no room in its data directory and told the user it could not
 * keep a history. A path {@link ShadowStatFs#registerStats} was given still reports what it was
 * given. Added to the shadow map by name, by {@code SimulatorSandbox}.
 */
@Implements(className = "android.os.StatFs", isInAndroidSdk = false)
public class SimulatorShadowStatFs extends ShadowStatFs {

  @Implementation
  @Override
  protected void restat(String path) {
    super.restat(path);
    File file = new File(path);
    // Only this StatFs takes the host's figures: nothing is registered, so a test's own
    // registration, before or after, is what every StatFs of its path reports.
    if (registeredFor(path) == null && file.exists()) {
      Object stats =
          ReflectionHelpers.callConstructor(
              ReflectionHelpers.loadClass(
                  ShadowStatFs.class.getClassLoader(), ShadowStatFs.class.getName() + "$Stats"),
              ClassParameter.from(int.class, blocks(file.getTotalSpace())),
              ClassParameter.from(int.class, blocks(file.getFreeSpace())),
              ClassParameter.from(int.class, blocks(file.getUsableSpace())));
      ReflectionHelpers.setField(ShadowStatFs.class, this, "stat", stats);
    }
  }

  /** The registered path whose figures [path] takes, as Robolectric's lookup finds it. */
  private static String registeredFor(String path) {
    TreeMap<String, ?> stats = ReflectionHelpers.getStaticField(ShadowStatFs.class, "stats");
    synchronized (stats) {
      Map.Entry<String, ?> entry = stats.floorEntry(path);
      while (entry != null) {
        if (path.startsWith(entry.getKey())) return entry.getKey();
        entry = stats.lowerEntry(entry.getKey());
      }
    }
    return null;
  }

  private static int blocks(long bytes) {
    return (int) Math.min(Integer.MAX_VALUE, bytes / BLOCK_SIZE);
  }
}
