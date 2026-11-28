package ee.schimke.composeai.simulator.shadows;

import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import ee.schimke.composeai.simulator.DeviceStorage;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.shadows.ShadowStorageManager;
import org.robolectric.util.ReflectionHelpers;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Robolectric's {@code StorageManager} shadow, its volume list answered by the device's {@code
 * mount} service ({@link DeviceStorage}) as {@code StorageManager}'s own {@code getVolumeList}
 * asks it. Robolectric's shadow keeps a list of its own, empty unless a test adds to it; volumes
 * added so ({@code addStorageVolume}) follow the service's. {@code getUuidForPath} and {@code
 * getPrimaryStorageVolume} are not shadowed: the platform's code runs, on the service. Added to the
 * shadow map by {@code SimulatorSandbox}.
 */
@Implements(StorageManager.class)
public class SimulatorShadowStorageManager extends ShadowStorageManager {

  @Implementation
  protected static StorageVolume[] getVolumeList(int userId, int flags) {
    List<StorageVolume> volumes = new ArrayList<>(Arrays.asList(DeviceStorage.volumeList(flags)));
    volumes.addAll(Arrays.asList(ShadowStorageManager.getVolumeList(userId, flags)));
    return volumes.toArray(new StorageVolume[0]);
  }

  @Implementation(minSdk = 24)
  @Override
  protected List<StorageVolume> getStorageVolumes() {
    return new ArrayList<>(Arrays.asList(getVolumeList(0, 0)));
  }

  /**
   * The platform's: the volume whose path holds [file]'s canonical path, or null. A file in one of
   * the directories Robolectric keeps the shared storage in besides its root (the apps' external
   * directories) is on the primary volume, as it is on a device.
   */
  @Implementation(minSdk = 24)
  @Override
  public StorageVolume getStorageVolume(File file) {
    StorageVolume[] volumes = getVolumeList(0, 0);
    StorageVolume volume =
        ReflectionHelpers.callStaticMethod(
            StorageManager.class,
            "getStorageVolume",
            ClassParameter.from(StorageVolume[].class, volumes),
            ClassParameter.from(File.class, file));
    if (volume != null || volumes.length == 0 || !volumes[0].isPrimary()) return volume;
    File canonical;
    try {
      canonical = file.getCanonicalFile();
    } catch (IOException e) {
      return null;
    }
    for (File root : DeviceStorage.sharedRoots()) {
      for (File f = canonical; f != null; f = f.getParentFile()) {
        if (f.equals(root)) return volumes[0];
      }
    }
    return null;
  }
}
