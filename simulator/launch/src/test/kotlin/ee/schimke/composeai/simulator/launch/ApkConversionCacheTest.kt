package ee.schimke.composeai.simulator.launch

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The conversion cache against a converter that is not on its side: what a compromised (jailed)
 * converter leaves is taken only as regular files, and nothing it planted is written or deleted
 * through.
 */
class ApkConversionCacheTest {

  private val root = Files.createTempDirectory("conversion-cache").toFile()
  private val cache = ApkConversionCache(File(root, "cache"))
  private val apk = File(root, "app.apk").apply { writeText("not really an apk") }
  /** A host file the converter would like overwritten, and a directory it would like emptied. */
  private val outside = File(root, "outside").apply { mkdirs() }
  private val canary = File(outside, "settings.json").apply { writeText("keep") }

  @AfterTest
  fun cleanUp() {
    root.deleteRecursively()
  }

  private fun link(at: File, to: File) {
    Files.createSymbolicLink(at.toPath(), to.toPath())
  }

  @Test
  fun `a converter writes a scratch directory, and the entry gets copies of regular files`() {
    var given: File? = null
    val entry =
      cache.ensure(apk, "stamp") { out, _ ->
        given = out
        out.writeText("classes")
        ApkConversionCache.indexOf(out).writeText("index")
        // Planted beside its output: neither is the entry's, and neither is followed.
        link(File(out.parentFile, "conversion.json"), canary)
        link(File(out.parentFile, "escape"), outside)
        """{"ok":true}"""
      }
    assertTrue(given!!.parentFile != entry.classesJar.parentFile, "not the entry directory")
    assertFalse(given!!.parentFile.exists(), "the scratch directory is gone")
    assertEquals("classes", entry.classesJar.readText())
    assertTrue(Files.isRegularFile(entry.classesJar.toPath(), LinkOption.NOFOLLOW_LINKS))
    assertEquals("index", ApkConversionCache.indexOf(entry.classesJar).readText())
    assertEquals("""{"ok":true}""", entry.summary)
    assertEquals("keep", canary.readText(), "the summary was not written through a link")
    assertTrue(outside.isDirectory && canary.isFile, "nothing outside was deleted")
  }

  @Test
  fun `has answers whether ensure would convert`() {
    assertFalse(cache.has(apk, "stamp"))
    cache.ensure(apk, "stamp") { out, _ ->
      out.writeText("classes")
      "{}"
    }
    assertTrue(cache.has(apk, "stamp"))
    assertFalse(cache.has(apk, "another-converter"), "a newer converter converts again")
  }

  @Test
  fun `classes that are a link are refused, and the target is untouched`() {
    assertFailsWith<IllegalStateException> {
      cache.ensure(apk, "stamp") { out, _ ->
        link(out, canary)
        "{}"
      }
    }
    assertEquals("keep", canary.readText())
    assertFalse(File(root, "cache").walkTopDown().any { it.name == "classes.jar" })
  }

  @Test
  fun `an index that is a link is not copied in`() {
    val entry =
      cache.ensure(apk, "stamp") { out, _ ->
        out.writeText("classes")
        link(ApkConversionCache.indexOf(out), canary)
        "{}"
      }
    assertFalse(ApkConversionCache.indexOf(entry.classesJar).exists())
    assertEquals("keep", canary.readText())
  }

  @Test
  fun `a rebuild hands the hook the new entry and the previous build, and what it keeps stays`() {
    cache.ensure(apk, "stamp") { out, _ ->
      out.writeText("v1")
      // A build is reused for its classes only with the index the converter writes beside them.
      ApkConversionCache.indexOf(out).writeText("index")
      "{}"
    }
    apk.writeText("a rebuilt apk")
    var seen: Pair<File, File?>? = null
    val entry =
      cache.ensure(
        apk,
        "stamp",
        converted = { entryDir, previous ->
          seen = entryDir to previous
          // As the CLI keeps the previous build's relocation inputs.
          previous?.let { it.copyTo(File(entryDir, "previous-classes.jar")) }
        },
      ) { out, previous ->
        assertEquals("v1", previous?.readText(), "the previous build is there to reuse")
        out.writeText("v2")
        "{}"
      }
    assertEquals(entry.classesJar.parentFile, seen!!.first, "the entry, not the scratch directory")
    assertEquals("v2", entry.classesJar.readText())
    assertEquals("v1", File(entry.classesJar.parentFile, "previous-classes.jar").readText())
  }
}
