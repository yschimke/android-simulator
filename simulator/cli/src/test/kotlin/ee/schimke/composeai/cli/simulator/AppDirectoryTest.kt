package ee.schimke.composeai.cli.simulator

import java.io.File
import java.nio.file.Files
import java.util.Base64
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AppDirectoryTest {

  /** A directory holding one APK, the CLI's own system package (a real binary manifest). */
  private fun dirWithApk(): Pair<File, File> {
    val dir = Files.createTempDirectory("apps").toFile()
    val made = SystemApk.ensure(File(dir, "tmp"), ApkFormFactor.PHONE, 36)
    val apk = File(dir, "system.apk")
    made.copyTo(apk)
    File(dir, "tmp").deleteRecursively()
    return dir to apk
  }

  @Test
  fun `an APK added is indexed with its package`() {
    val (dir, _) = dirWithApk()
    val apps = AppDirectory(dir).refresh()
    assertEquals(listOf(SystemApk.PACKAGE), apps.map { it.packageName })
    assertTrue(File(dir, ".android-simulator/index.json").isFile)
    dir.deleteRecursively()
  }

  @Test
  fun `what an app told is kept across launches, and forgotten when its APK changes or goes`() {
    val (dir, apk) = dirWithApk()
    AppDirectory(dir).refresh()
    val png = Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3))
    AppDirectory(dir).apply { refresh() }.learn(SystemApk.PACKAGE, "System", mapOf("A" to png))

    // The next launch reads it back from the index.
    val again = AppDirectory(dir).refresh().single()
    assertEquals("System", again.label)
    val icon = File(dir, ".android-simulator/" + again.icons.getValue("A"))
    assertTrue(icon.readBytes().contentEquals(byteArrayOf(1, 2, 3)))

    // Replaced: read again, and what was learned of the old one dropped.
    apk.setLastModified(apk.lastModified() + 10_000)
    val replaced = AppDirectory(dir).refresh().single()
    assertNull(replaced.label)
    assertFalse(icon.exists())

    // Removed: gone from the index.
    apk.delete()
    assertEquals(emptyList(), AppDirectory(dir).refresh())
    dir.deleteRecursively()
  }

  @Test
  fun `a file that is not an APK is left out`() {
    val (dir, _) = dirWithApk()
    File(dir, "broken.apk").writeText("not a zip")
    val warnings = mutableListOf<String>()
    val apps = AppDirectory(dir).refresh { warnings += it }
    assertEquals(1, apps.size)
    assertEquals(listOf("broken.apk is not a readable APK; left out"), warnings)
    dir.deleteRecursively()
  }
}
