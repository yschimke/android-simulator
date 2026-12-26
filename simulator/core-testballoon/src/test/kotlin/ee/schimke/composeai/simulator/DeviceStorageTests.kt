package ee.schimke.composeai.simulator

import android.app.Application
import android.os.Environment
import android.os.storage.StorageManager
import de.infix.testBalloon.integration.robolectric.RobolectricTestSuiteContent
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.util.UUID
import kotlin.math.abs
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import org.robolectric.RuntimeEnvironment

private class Storage {
  val app: Application = RuntimeEnvironment.getApplication()
  val storage: StorageManager

  init {
    DeviceStorage.install(app)
    storage = app.getSystemService(StorageManager::class.java)
  }
}

internal class DeviceStorageTests :
  RobolectricTestSuiteContent({
    testFixture { Storage() } asContextForEach
      {
        testSuite("is on the internal volume") {
          val paths: Map<String, Storage.() -> File> =
            mapOf(
              "the files directory" to { app.filesDir },
              "the cache directory" to { app.cacheDir },
              "the data directory" to { app.dataDir },
              "the device's data directory" to { Environment.getDataDirectory() },
              "shared storage" to { Environment.getExternalStorageDirectory() },
              "a file in shared storage" to
                {
                  File(Environment.getExternalStorageDirectory(), "Download/a.txt")
                },
              "the external files directory" to { app.getExternalFilesDir(null)!! },
            )
          for ((name, path) in paths) {
            test(name) { assertEquals(StorageManager.UUID_DEFAULT, storage.getUuidForPath(path())) }
          }
        }

        test("an unknown path is on no volume") {
          assertFailsWith<FileNotFoundException> {
            storage.getUuidForPath(File("/nonexistent-volume/file"))
          }
        }

        test("allocatable bytes are the free space of the internal volume") {
          // Robolectric's Environment.getDataDirectory() is a /data the host does not have; the
          // app's data directory is on the host's disk.
          val free = app.dataDir.usableSpace
          val allocatable = storage.getAllocatableBytes(storage.getUuidForPath(app.cacheDir))
          assertTrue(allocatable > 0)
          // The host's disk, read twice: within a few MB of each other.
          assertTrue(abs(allocatable - free) < (64L shl 20))
          storage.allocateBytes(StorageManager.UUID_DEFAULT, 1024)
          assertFailsWith<IOException> {
            storage.allocateBytes(StorageManager.UUID_DEFAULT, Long.MAX_VALUE)
          }
          assertFailsWith<IOException> { storage.getAllocatableBytes(UUID.randomUUID()) }
        }

        test("the cache quota is the default and its size is what the cache holds") {
          val uuid = storage.getUuidForPath(app.cacheDir)
          assertEquals(64L shl 20, storage.getCacheQuotaBytes(uuid))
          val before = storage.getCacheSizeBytes(uuid)
          File(app.cacheDir, "blob").writeBytes(ByteArray(4096))
          assertEquals(before + 4096, storage.getCacheSizeBytes(uuid))
          assertFailsWith<IOException> { storage.getCacheQuotaBytes(UUID.randomUUID()) }
        }

        test("the primary volume is the emulated shared storage") {
          assertEquals(1, storage.storageVolumes.size)
          val primary = storage.primaryStorageVolume
          assertTrue(primary.isPrimary)
          assertTrue(primary.isEmulated)
          assertFalse(primary.isRemovable)
          assertEquals(Environment.MEDIA_MOUNTED, primary.state)
          assertEquals(StorageManager.UUID_DEFAULT, primary.storageUuid)
          assertNull(primary.uuid)
          assertEquals(Environment.getExternalStorageDirectory(), primary.directory)
        }

        test("the storage volume of a file") {
          val volume =
            storage.getStorageVolume(File(Environment.getExternalStorageDirectory(), "Music"))
          assertNotNull(volume)
          assertTrue(volume.isPrimary)
          assertTrue(storage.getStorageVolume(app.getExternalFilesDir(null)!!)!!.isPrimary)
          assertNull(storage.getStorageVolume(File("/nonexistent-volume/file")))
        }
      }
  })
