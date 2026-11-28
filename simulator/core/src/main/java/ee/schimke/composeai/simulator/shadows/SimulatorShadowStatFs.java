package ee.schimke.composeai.simulator.shadows;

import java.io.File;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;
import java.util.concurrent.ConcurrentHashMap;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowStatFs;
import org.robolectric.util.ReflectionHelpers;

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

  /** The paths this shadow registered, from the host; refreshed at each stat. */
  private static final Set<String> FROM_HOST = ConcurrentHashMap.newKeySet();

  @Implementation
  @Override
  protected void restat(String path) {
    String registeredAt = registeredFor(path);
    if (registeredAt == null || FROM_HOST.contains(registeredAt)) {
      File file = new File(path);
      if (file.exists()) {
        registerStats(
            path,
            blocks(file.getTotalSpace()),
            blocks(file.getFreeSpace()),
            blocks(file.getUsableSpace()));
        FROM_HOST.add(path);
      }
    }
    super.restat(path);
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
