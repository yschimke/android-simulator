package ee.schimke.composeai.simulator.launch

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * The conversion cache against a converter that is not on its side: what a compromised (jailed)
 * converter leaves is taken only as regular files, and nothing it planted is written or deleted
 * through.
 */
val ApkConversionCacheTest by testSuite {
  testFixture { ApkConversionCacheFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("a converter writes a scratch directory, and the entry gets copies of regular files") {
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

      test("has answers whether ensure would convert") {
        assertFalse(cache.has(apk, "stamp"))
        cache.ensure(apk, "stamp") { out, _ ->
          out.writeText("classes")
          "{}"
        }
        assertTrue(cache.has(apk, "stamp"))
        assertFalse(cache.has(apk, "another-converter"), "a newer converter converts again")
      }

      test("classes that are a link are refused, and the target is untouched") {
        assertFailsWith<IllegalStateException> {
          cache.ensure(apk, "stamp") { out, _ ->
            link(out, canary)
            "{}"
          }
        }
        assertEquals("keep", canary.readText())
        assertFalse(File(root, "cache").walkTopDown().any { it.name == "classes.jar" })
      }

      test("an index that is a link is not copied in") {
        val entry =
          cache.ensure(apk, "stamp") { out, _ ->
            out.writeText("classes")
            link(ApkConversionCache.indexOf(out), canary)
            "{}"
          }
        assertFalse(ApkConversionCache.indexOf(entry.classesJar).exists())
        assertEquals("keep", canary.readText())
      }

      test(
        "a rebuild hands the hook the new entry and the previous build, and what it keeps stays",
      ) {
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
        assertEquals(
          entry.classesJar.parentFile,
          seen!!.first,
          "the entry, not the scratch directory",
        )
        assertEquals("v2", entry.classesJar.readText())
        assertEquals("v1", File(entry.classesJar.parentFile, "previous-classes.jar").readText())
      }

      test("a release that renames the jars but keeps the converter keeps the stamp") {
        val platform = File(File(root, "android-36").apply { mkdirs() }, "android.jar")
        platform.writeText("platform")
        val converter = "${ApkConversionCache.CONVERTER_CLASSES}.class" to "converter"
        fun stamp(version: String, rest: String, converterBytes: String = converter.second) =
          ApkConversionCache.converterStamp(
            listOf(
              jar(
                version,
                "simulator-core-$version.jar",
                converter.first to converterBytes,
                "ee/schimke/composeai/simulator/Other.class" to rest,
              ),
              jar(version, "dex-tools-2.4.39.jar", "d2j.class" to "dex2jar"),
            ),
            platform,
          )

        val before = stamp("0.44.0", rest = "simulator 0.44")
        // The rest of the simulator changed, and every jar's name with it: no conversion is stale.
        assertEquals(before, stamp("0.45.0", rest = "simulator 0.45"))
        // The converter changed: every conversion is.
        assertTrue(
          before != stamp("0.46.0", rest = "simulator 0.46", converterBytes = "converter 2"),
        )
      }

      test("a jar's version is not part of its name in the stamp") {
        assertEquals(
          "simulator-core.jar",
          ApkConversionCache.unversioned("simulator-core-0.45.0.jar"),
        )
        assertEquals("dex-tools.jar", ApkConversionCache.unversioned("dex-tools-2.4.39.jar"))
        assertEquals(
          "simulator-wear.jar",
          ApkConversionCache.unversioned("simulator-wear-0.46.0-SNAPSHOT.jar"),
        )
        assertEquals("simulator-wear.jar", ApkConversionCache.unversioned("simulator-wear.jar"))
        assertEquals(
          "simulator-wear-complications.jar",
          ApkConversionCache.unversioned("simulator-wear-complications.jar"),
        )
      }

      test("with a version file the stamp follows the version, not the converter's bytes") {
        val platform = File(File(root, "android-36").apply { mkdirs() }, "android.jar")
        platform.writeText("platform")
        val stub = "com/google/android/wearable/A.class"
        var n = 0
        fun stamp(
          version: String,
          converterBytes: String,
          wearClasses: List<Pair<String, ByteArray>> = listOf(stub to classBytes<ShapeOne>()),
        ): String {
          val dir = "v${n++}"
          return ApkConversionCache.converterStamp(
            listOf(
              jar(
                dir,
                "simulator-core-0.$n.0.jar",
                "${ApkConversionCache.CONVERTER_CLASSES}.class" to converterBytes,
                ApkConversionCache.CONVERTER_VERSION to "# comment\nversion=$version\nsource=abc\n",
              ),
              binaryJar(dir, "simulator-wear-0.$n.0.jar", wearClasses),
            ),
            platform,
          )
        }

        val before = stamp("1", "converter")
        // A refactor that keeps the output: the version stays, and so does every cache entry.
        assertEquals(before, stamp("1", "converter, refactored"))
        // A shared-library stub's code changed, not its shape: nothing the converter reads did.
        assertEquals(
          before,
          stamp("1", "converter", listOf(stub to classBytes<ShapeOneOtherCode>())),
        )
        // Its methods or supertypes changed: frames and method resolution read them.
        assertTrue(before != stamp("1", "converter", listOf(stub to classBytes<ShapeTwo>())))
        // A bumped version reconverts.
        assertTrue(before != stamp("2", "converter"))
        // A new shared-library class: the converter now drops it from an APK.
        assertTrue(
          before !=
            stamp(
              "1",
              "converter",
              listOf(
                stub to classBytes<ShapeOne>(),
                "com/google/wear/B.class" to classBytes<ShapeOne>(),
              ),
            ),
        )
      }

      test("a class's shape is its supertypes and instance methods") {
        val one = ApkConversionCache.classShape(classBytes<ShapeOne>())!!
        assertEquals(one, ApkConversionCache.classShape(classBytes<ShapeOneOtherCode>()))
        assertTrue("super=java/lang/Object" in one, one)
        assertTrue("value()I" in one, one)
        val two = ApkConversionCache.classShape(classBytes<ShapeTwo>())!!
        assertTrue("interfaces=java/lang/Runnable" in two, two)
        assertTrue("run()V" in two, two)
        assertEquals(null, ApkConversionCache.classShape("not a class".toByteArray()))
      }

      test("a version file's version is its version line") {
        assertEquals("3", ApkConversionCache.versionOf("# about\nversion=3\nsource=abc\n"))
        assertEquals("3", ApkConversionCache.versionOf("  version = 3 \n"))
      }
    }
}

private class ApkConversionCacheFixture {
  val root = Files.createTempDirectory("conversion-cache").toFile()

  val cache = ApkConversionCache(File(root, "cache"))

  val apk = File(root, "app.apk").apply { writeText("not really an apk") }

  /** A host file the converter would like overwritten, and a directory it would like emptied. */
  val outside = File(root, "outside").apply { mkdirs() }

  val canary = File(outside, "settings.json").apply { writeText("keep") }

  fun cleanUp() {
    root.deleteRecursively()
  }

  fun link(at: File, to: File) {
    Files.createSymbolicLink(at.toPath(), to.toPath())
  }

  /** A jar of [entries] (name to bytes) at [name], in its own directory. */
  fun jar(dir: String, name: String, vararg entries: Pair<String, String>): File =
    File(File(root, dir).apply { mkdirs() }, name).also { file ->
      java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
        for ((entry, bytes) in entries) {
          // A fixed time: a jar hashed whole must not differ by when the test wrote it.
          zip.putNextEntry(java.util.zip.ZipEntry(entry).apply { time = FIXED_ZIP_TIME })
          zip.write(bytes.toByteArray())
          zip.closeEntry()
        }
      }
    }

  inline fun <reified T> classBytes(): ByteArray =
    T::class.java.getResourceAsStream("${T::class.java.simpleName}.class")!!.use { it.readBytes() }

  fun binaryJar(dir: String, name: String, entries: List<Pair<String, ByteArray>>): File =
    File(File(root, dir).apply { mkdirs() }, name).also { file ->
      java.util.zip.ZipOutputStream(file.outputStream()).use { zip ->
        for ((entry, bytes) in entries) {
          // A fixed time: a jar hashed whole must not differ by when the test wrote it.
          zip.putNextEntry(java.util.zip.ZipEntry(entry).apply { time = FIXED_ZIP_TIME })
          zip.write(bytes)
          zip.closeEntry()
        }
      }
    }
}

/** Shared-library stand-ins for the stamp tests: the same shape, other code, another shape. */
class ShapeOne {
  fun value(): Int = 1
}

class ShapeOneOtherCode {
  fun value(): Int = 2
}

class ShapeTwo : Runnable {
  fun value(): Int = 1

  override fun run() {}
}

/** 2000-01-01T00:00:00Z, for every entry of the stamp tests' jars. */
private const val FIXED_ZIP_TIME = 946_684_800_000L
