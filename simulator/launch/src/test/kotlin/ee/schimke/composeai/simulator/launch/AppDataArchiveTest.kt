package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.AppDataArchive.Layout
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/** Whose app data an archive is, and the simulator's as apksim takes it. */
val AppDataArchiveTest by testSuite {
  fun zip(vararg files: Pair<String, String>): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      for ((name, text) in files) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(text.toByteArray())
        zip.closeEntry()
      }
    }
    return out.toByteArray()
  }

  test("an archive says which engine it is of, and whether it has the simulator's keys") {
    fun layout(vararg files: Pair<String, String>) = AppDataArchive.layoutOf(zip(*files))
    val prefs = "data/shared_prefs/a.xml" to "<map/>"
    assertEquals(Layout.APKSIM, layout(prefs, AppDataArchive.APKSIM_ABOUT to "{}"))
    assertEquals(Layout.SIMULATOR, layout(prefs))
    assertEquals(Layout.SIMULATOR, layout(prefs, "keystore.json" to "{ }\n"), "no key in it")
    val key = "keystore.json" to """{"_androidx_security_master_key_":{"key":"AAAA"}}"""
    assertEquals(Layout.SIMULATOR_WITH_KEYS, layout(key, prefs))
    // A file of the app's own by either name says nothing.
    assertEquals(
      Layout.SIMULATOR,
      layout("data/files/keystore.json" to "x", "data/files/apksim-data.json" to "x"),
    )
  }

  test("what is no archive, or only part of one, is left to the launch that unpacks it") {
    assertEquals(Layout.SIMULATOR, AppDataArchive.layoutOf("not a zip".toByteArray()))
    val whole = zip("data/a" to "a".repeat(1000), AppDataArchive.APKSIM_ABOUT to "{}")
    assertEquals(Layout.SIMULATOR, AppDataArchive.layoutOf(whole.copyOf(40)))
  }

  test("links and caches stay out of an archive") {
    val dir = createTempDirectory().toFile()
    val outside = createTempDirectory().toFile()
    try {
      File(outside, "secret").writeText("the host's")
      AppDataArchive.unzip(zip("data/files/a" to "one", "data/cache/b" to "two"), dir)
      Files.createSymbolicLink(File(dir, "data/file").toPath(), File(outside, "secret").toPath())
      Files.createSymbolicLink(File(dir, "data/folder").toPath(), outside.toPath())
      val names =
        ZipInputStream(AppDataArchive.zip(dir).inputStream()).use { zip ->
          generateSequence { zip.nextEntry?.name }.toList()
        }
      assertEquals(listOf("data/files/a"), names)
    } finally {
      dir.deleteRecursively()
      outside.deleteRecursively()
    }
  }

  test("the simulator's data is moved to where apksim has it, and its own is left alone") {
    val dir = createTempDirectory().toFile()
    try {
      AppDataArchive.unzip(zip("data/files/a" to "one", "external/Download/b" to "two"), dir)
      AppDataArchive.forApksim(dir, "com.example")
      assertEquals("one", File(dir, "data/files/a").readText())
      assertEquals("two", File(dir, "device/sdcard/Download/b").readText())
      assertFalse(File(dir, "external").exists())
      val about = File(dir, AppDataArchive.APKSIM_ABOUT)
      assertTrue(""""package":"com.example"""" in about.readText(), about.readText())
      about.writeText("its own")
      File(dir, "external").mkdir()
      AppDataArchive.forApksim(dir, "com.example")
      assertEquals("its own", about.readText())
      assertTrue(File(dir, "external").isDirectory)
    } finally {
      dir.deleteRecursively()
    }
  }
}
