package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.os.Environment;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowStorageManager;
import java.io.File;
import java.io.FileNotFoundException;
import java.io.IOException;
import java.util.List;
import java.util.UUID;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;

/**
 * {@link DeviceStorage}: {@code StorageManager} answers as a device with one primary internal
 * volume — the platform's {@code getUuidForPath} on the {@code mount} service, and the volume
 * list Robolectric shadows answered from it.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 34, shadows = {SimulatorShadowStorageManager.class})
public class DeviceStorageTest {

  private Application app;
  private StorageManager storage;

  @BeforeEach
  public void setUp() {
    app = RuntimeEnvironment.getApplication();
    DeviceStorage.install(app);
    storage = app.getSystemService(StorageManager.class);
  }

  @Test
  public void appDataDirectoriesAreOnTheInternalVolume() throws Exception {
    assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(app.getFilesDir()));
    assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(app.getCacheDir()));
    assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(app.getDataDir()));
    assertEquals(
        StorageManager.UUID_DEFAULT, storage.getUuidForPath(Environment.getDataDirectory()));
  }

  @Test
  public void sharedStorageIsOnTheInternalVolume() throws Exception {
    File sdcard = Environment.getExternalStorageDirectory();
    assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(sdcard));
    assertEquals(
        StorageManager.UUID_DEFAULT, storage.getUuidForPath(new File(sdcard, "Download/a.txt")));
    assertEquals(
        StorageManager.UUID_DEFAULT, storage.getUuidForPath(app.getExternalFilesDir(null)));
  }

  @Test
  public void unknownPathIsOnNoVolume() {
    assertThrows(
        FileNotFoundException.class,
        () -> storage.getUuidForPath(new File("/nonexistent-volume/file")));
  }

  @Test
  public void allocatableBytesAreTheFreeSpaceOfTheInternalVolume() throws Exception {
    // Robolectric's Environment.getDataDirectory() is a /data the host does not have; the app's
    // data directory is on the host's disk.
    long free = app.getDataDir().getUsableSpace();
    long allocatable = storage.getAllocatableBytes(storage.getUuidForPath(app.getCacheDir()));
    assertTrue(allocatable > 0);
    // The host's disk, read twice: within a few MB of each other.
    assertTrue(Math.abs(allocatable - free) < 64L << 20);
    storage.allocateBytes(StorageManager.UUID_DEFAULT, 1024);
    assertThrows(
        IOException.class,
        () -> storage.allocateBytes(StorageManager.UUID_DEFAULT, Long.MAX_VALUE));
    assertThrows(IOException.class, () -> storage.getAllocatableBytes(UUID.randomUUID()));
  }

  @Test
  public void cacheQuotaIsTheDefaultAndSizeIsWhatTheCacheHolds() throws Exception {
    UUID uuid = storage.getUuidForPath(app.getCacheDir());
    assertEquals(64L << 20, storage.getCacheQuotaBytes(uuid));
    long before = storage.getCacheSizeBytes(uuid);
    java.nio.file.Files.write(new File(app.getCacheDir(), "blob").toPath(), new byte[4096]);
    assertEquals(before + 4096, storage.getCacheSizeBytes(uuid));
    assertThrows(IOException.class, () -> storage.getCacheQuotaBytes(UUID.randomUUID()));
  }

  @Test
  public void primaryVolumeIsTheEmulatedSharedStorage() {
    List<StorageVolume> volumes = storage.getStorageVolumes();
    assertEquals(1, volumes.size());
    StorageVolume primary = storage.getPrimaryStorageVolume();
    assertTrue(primary.isPrimary());
    assertTrue(primary.isEmulated());
    assertEquals(false, primary.isRemovable());
    assertEquals(Environment.MEDIA_MOUNTED, primary.getState());
    assertEquals(StorageManager.UUID_DEFAULT, primary.getStorageUuid());
    assertNull(primary.getUuid());
    assertEquals(Environment.getExternalStorageDirectory(), primary.getDirectory());
  }

  @Test
  public void storageVolumeOfAFile() {
    StorageVolume volume =
        storage.getStorageVolume(new File(Environment.getExternalStorageDirectory(), "Music"));
    assertNotNull(volume);
    assertTrue(volume.isPrimary());
    assertTrue(storage.getStorageVolume(app.getExternalFilesDir(null)).isPrimary());
    assertNull(storage.getStorageVolume(new File("/nonexistent-volume/file")));
  }
}
