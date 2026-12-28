package ee.schimke.composeai.cli.simulator.device

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

val DeviceStorageTest by testSuite {
  testFixture { DeviceStorageFixture() } closeWith
    {
      tearDown()
    } asContextForEach
    {
      test("resolve rejects backslash traversal and enforces canonical containment") {
        val volumeDir = File(root, "usb-vol").apply { mkdirs() }
        val storage = DeviceStorage(root, volumes = { mapOf("1A2B-3C4D" to volumeDir) })

        // Normal paths resolve inside their root.
        val normal = storage.resolve("/sdcard/Download/file.txt")
        assertNotNull(normal)
        assertEquals(File(root, "sdcard/Download/file.txt").canonicalFile, normal.canonicalFile)

        val volFile = storage.resolve("/storage/1A2B-3C4D/notes.txt")
        assertNotNull(volFile)
        assertEquals(File(volumeDir, "notes.txt").canonicalFile, volFile.canonicalFile)

        // Backslash traversal is rejected for both built-in areas and mounted volumes.
        assertNull(storage.resolve("""/sdcard/..\..\etc\passwd"""))
        assertNull(storage.resolve("""/data/local/tmp/..\evil"""))
        assertNull(storage.resolve("""/storage/1A2B-3C4D/..\..\secret.txt"""))

        // Forward-slash traversal out of writable areas resolves outside areas -> null.
        assertNull(storage.resolve("/sdcard/../../etc/passwd"))
        assertNull(storage.resolve("/storage/1A2B-3C4D/../../etc/passwd"))

        // Symlink escaping the writable root is blocked by canonical containment.
        val outside = File(root, "outside").apply { mkdirs() }
        val sdcard = File(root, "sdcard").apply { mkdirs() }
        Files.createSymbolicLink(File(sdcard, "escape").toPath(), outside.toPath())
        assertNull(storage.resolve("/sdcard/escape/secret.txt"))
      }

      test("normalize collapses backslashes as path separators") {
        assertEquals("/etc/passwd", DeviceStorage.normalize("""/sdcard/..\..\etc\passwd"""))
      }
    }
}

private class DeviceStorageFixture {
  val root: File = Files.createTempDirectory("device-storage-test").toFile()

  fun tearDown() {
    root.deleteRecursively()
  }
}
