package ee.schimke.composeai.simulator.launch

import java.io.File
import java.nio.file.Files
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

/** [ApkPackage] reads what an APK says about itself, and no more of the host's memory for it. */
class ApkPackageTest {
  private val dir = Files.createTempDirectory("apk-package").toFile()

  @AfterTest
  fun cleanUp() {
    dir.deleteRecursively()
  }

  @Test
  fun `a manifest's package and processes`() {
    val apk =
      BinaryManifests.apk(
        File(dir, "a.apk"),
        BinaryManifests.manifest("com.example", listOf(":remote", "com.other")),
      )
    assertEquals("com.example", ApkPackage.name(apk))
    assertEquals(
      listOf("com.example", "com.example:remote", "com.other"),
      ApkPackage.processes(apk),
    )
  }

  @Test
  fun `a manifest that expands past the cap is refused, not read`() {
    // A few kilobytes of deflate, megabytes once read (audit H5).
    val bomb = BinaryManifests.manifest("com.bomb") + ByteArray(ApkPackage.MAX_MANIFEST_BYTES)
    val apk = BinaryManifests.apk(File(dir, "bomb.apk"), bomb)
    assertTrue(apk.length() < 64 * 1024, "${apk.length()}")
    assertFailsWith<ApkPackage.ManifestTooLarge> { ApkPackage.name(apk) }
    assertFailsWith<ApkPackage.ManifestTooLarge> { ApkPackage.processes(apk) }
  }

  @Test
  fun `a string pool whose every index names one long string costs no more than the manifest`() {
    // A million indices at one 30,000-byte string: decoded eagerly, 60 GB of UTF-16.
    val manifest = BinaryManifests.aliasedPool(count = 1_000_000, length = 30_000)
    assertEquals(emptyList(), ApkPackage.processes(manifest))
    assertEquals(null, ApkPackage.name(manifest))
  }

  @Test
  fun `a string pool counting more strings than its chunk holds is read as none`() {
    val manifest = BinaryManifests.aliasedPool(count = 4, length = 4)
    // The count says four; rewrite it to a billion, past what the chunk's size can hold.
    java.nio.ByteBuffer.wrap(manifest)
      .order(java.nio.ByteOrder.LITTLE_ENDIAN)
      .putInt(8 + 8, 1_000_000_000)
    assertEquals(emptyList(), ApkPackage.processes(manifest))
  }
}

/** The launcher, not the APK, decides how many JVMs an app may run (audit H4). */
class AppProcessLimitTest {
  private val dir = Files.createTempDirectory("app-processes").toFile()

  @AfterTest
  fun cleanUp() {
    dir.deleteRecursively()
  }

  @Test
  fun `an app declaring more processes than a launch allows is refused`() {
    val many =
      BinaryManifests.apk(
        File(dir, "many.apk"),
        BinaryManifests.manifest("com.many", (1..200).map { ":p$it" }),
      )
    val refused =
      assertFailsWith<IllegalArgumentException> {
        AppSimulatorLauncher.otherProcesses(many, AppSimulatorLaunch.DEFAULT_MAX_PROCESSES)
      }
    assertTrue("201 processes" in refused.message!!, refused.message)
    val two =
      BinaryManifests.apk(File(dir, "two.apk"), BinaryManifests.manifest("com.two", listOf(":r")))
    assertEquals(listOf("com.two:r"), AppSimulatorLauncher.otherProcesses(two, 4))
  }
}
