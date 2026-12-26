package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

/**
 * Split APKs merged into one. The fixtures under `splits/` are a base, a density (`xxhdpi`) and a
 * language (`de`) split made by aapt2 and signed (`make-fixtures.sh`): styled strings in both the
 * base's and the language split's pools, plurals, and a drawable only the density split has a
 * density of.
 */
val SplitApksTest by testSuite {
  testFixture { SplitApksFixture() } asContextForEach
    {
      test("a merged table holds every entry of the base and its splits") {
        val merged = ArscMerger.merge(arsc(base), listOf(arsc(xxhdpi), arsc(de)))

        val expected =
          (ArscMerger.describe(arsc(base)) +
              ArscMerger.describe(arsc(xxhdpi)) +
              ArscMerger.describe(arsc(de)))
            .toSortedSet()
        assertEquals(expected, ArscMerger.describe(merged).toSortedSet())
        // Both pools' styled strings keep their spans, renamed with their pool.
        val lines = ArscMerger.describe(merged)
        assertTrue(lines.any { "\"Hello bold world\" b:6,9" in it }, lines.joinToString("\n"))
        assertTrue(lines.any { "\"Hallo kursiv Welt\" i:6,11" in it }, lines.joinToString("\n"))
      }

      test("a splits type id offset is applied before its types are joined") {
        // The language split has only strings: number its types from there on, as a table with a
        // typeIdOffset does, and the merge must place its entries exactly where it did before.
        val plain = ArscMerger.merge(arsc(base), listOf(arsc(de)))
        val offsets =
          (1..40).filter { runCatching { ArscMerger.withTypeIdOffset(arsc(de), it) }.isSuccess }
        assertTrue(offsets.isNotEmpty(), "the split's types start above 1")
        val shifted = ArscMerger.withTypeIdOffset(arsc(de), offsets.max())
        assertNotEquals(arsc(de).toList(), shifted.toList())
        assertEquals(ArscMerger.describe(arsc(de)), ArscMerger.describe(shifted))
        val merged = ArscMerger.merge(arsc(base), listOf(shifted))
        assertEquals(ArscMerger.describe(plain), ArscMerger.describe(merged))
      }

      test("the order of splits does not change the entries") {
        val one = ArscMerger.merge(arsc(base), listOf(arsc(xxhdpi), arsc(de)))
        val other = ArscMerger.merge(arsc(base), listOf(arsc(de), arsc(xxhdpi)))

        assertEquals(
          ArscMerger.describe(one).toSortedSet(),
          ArscMerger.describe(other).toSortedSet(),
        )
      }

      test("the manifest names the package and the split") {
        val manifest = { apk: File ->
          ZipFile(apk).use { zip ->
            zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes()
          }
        }

        assertEquals("com.example.splits" to null, SplitApks.manifestIdentity(manifest(base)))
        assertEquals("config.xxhdpi_v4", SplitApks.manifestIdentity(manifest(xxhdpi)).second)
        assertEquals("config.de", SplitApks.manifestIdentity(manifest(de)).second)
      }

      test("a merged apk has the splits files aligned and the bases signature") {
        val out = File(dir, "merged.apk")

        val merged = SplitApks.merge(listOf(de, base, xxhdpi), out)

        assertEquals("com.example.splits", merged.packageName)
        assertEquals(setOf("config.de", "config.xxhdpi_v4"), merged.splits.toSet())
        ZipFile(out).use { zip ->
          assertNotNull(zip.getEntry("res/drawable-xxhdpi-v4/dot.png"))
          assertNotNull(zip.getEntry("res/drawable-mdpi-v4/dot.png"))
          val table = zip.getEntry("resources.arsc")
          assertEquals(ZipEntry.STORED, table.method)
          assertEquals(
            ArscMerger.describe(ArscMerger.merge(arsc(base), listOf(arsc(de), arsc(xxhdpi))))
              .toSortedSet(),
            ArscMerger.describe(zip.getInputStream(table).readBytes()).toSortedSet(),
          )
        }
        val bytes = out.readBytes()
        assertEquals(0L, dataOffset(bytes, "resources.arsc") % 4, "resources.arsc is aligned")
        val cd = centralDirectory(bytes)
        assertEquals("APK Sig Block 42", String(bytes, cd - 16, 16, Charsets.US_ASCII))
      }

      test("a feature splits code is numbered after the bases") {
        // A split carrying code: the language split, with a dex of its own.
        val feature = File(dir, "feature.apk")
        rewriteZip(de, feature) { put("classes.dex", byteArrayOf(1, 2, 3)) }
        val baseWithDex = File(dir, "base-with-dex.apk")
        rewriteZip(base, baseWithDex) {
          put("classes.dex", byteArrayOf(9))
          put("classes2.dex", byteArrayOf(8))
        }

        SplitApks.merge(listOf(baseWithDex, feature), File(dir, "merged.apk"))

        ZipFile(File(dir, "merged.apk")).use { zip ->
          assertEquals(
            listOf<Byte>(9),
            zip.getInputStream(zip.getEntry("classes.dex")).readBytes().toList(),
          )
          assertEquals(
            listOf<Byte>(8),
            zip.getInputStream(zip.getEntry("classes2.dex")).readBytes().toList(),
          )
          assertEquals(
            listOf<Byte>(1, 2, 3),
            zip.getInputStream(zip.getEntry("classes3.dex")).readBytes().toList(),
          )
        }
      }

      test("a base without resources takes its splits tables") {
        val bare = File(dir, "bare.apk")
        ZipFile(base).use { src ->
          ZipOutputStream(bare.outputStream()).use { zip ->
            for (e in src.entries()) {
              if (e.name == "resources.arsc" || e.name.startsWith("META-INF/")) continue
              zip.putNextEntry(ZipEntry(e.name))
              zip.write(src.getInputStream(e).readBytes())
              zip.closeEntry()
            }
          }
        }
        val out = File(dir, "merged.apk")

        SplitApks.merge(listOf(bare, de, xxhdpi), out)

        assertEquals(
          (ArscMerger.describe(arsc(de)) + ArscMerger.describe(arsc(xxhdpi))).toSortedSet(),
          ArscMerger.describe(arsc(out)).toSortedSet(),
        )
      }

      test("a splits service descriptors are joined with the bases and its signature dropped") {
        val baseWithService = File(dir, "base-service.apk")
        rewriteZip(base, baseWithService) {
          put("META-INF/services/com.example.Api", "com.example.BaseImpl\n".toByteArray())
        }
        val feature = File(dir, "feature.apk")
        rewriteZip(de, feature) {
          put(
            "META-INF/services/com.example.Api",
            "# from the feature\ncom.example.FeatureImpl\n".toByteArray(),
          )
          put("META-INF/FEATURE.SF", byteArrayOf(1))
        }

        SplitApks.merge(listOf(baseWithService, feature), File(dir, "merged.apk"))

        ZipFile(File(dir, "merged.apk")).use { zip ->
          assertEquals(
            "com.example.BaseImpl\ncom.example.FeatureImpl\n",
            String(
              zip.getInputStream(zip.getEntry("META-INF/services/com.example.Api")).readBytes(),
            ),
          )
          assertEquals(null, zip.getEntry("META-INF/FEATURE.SF"))
        }
      }

      test("a set without one base is refused") {
        assertFailsWith<SplitApks.Unsupported> {
          SplitApks.merge(listOf(de, xxhdpi), File(dir, "x.apk"))
        }
        assertFailsWith<SplitApks.Unsupported> {
          SplitApks.merge(
            listOf(base, fixture("base.apk").copyTo(File(dir, "b2.apk"))),
            File(dir, "y.apk"),
          )
        }
      }

      test("bundles are recognised by their shape") {
        val apkm = File(dir, "app.apkm")
        zipOf(apkm, "base.apk" to base, "split_config.xxhdpi.apk" to xxhdpi)
        val zip = File(dir, "app.zip")
        zipOf(zip, "base.apk" to base)
        val folder = File(dir, "folder").apply { mkdirs() }
        base.copyTo(File(folder, "base.apk"))

        assertTrue(SplitApks.isBundle(apkm))
        assertTrue(SplitApks.isBundle(zip))
        assertTrue(SplitApks.isBundle(folder))
        assertFalse(SplitApks.isBundle(base))
      }

      test("an apkm is merged once and cached") {
        val apkm = File(dir, "app.apkm")
        zipOf(
          apkm,
          "base.apk" to base,
          "split_config.xxhdpi.apk" to xxhdpi,
          "split_config.de.apk" to de,
        )
        val cache = File(dir, "cache")

        val first = SplitApks.ensure(apkm, cache, sdk = 35)
        val stamp = first.apk.lastModified()
        val second = SplitApks.ensure(apkm, cache, sdk = 35)

        assertEquals(first.apk, second.apk)
        assertEquals(stamp, second.apk.lastModified())
        assertEquals(setOf("config.xxhdpi_v4", "config.de"), second.splits.toSet())
      }

      test("concurrent launches of one bundle merge it once") {
        val apkm = File(dir, "app.apkm")
        zipOf(
          apkm,
          "base.apk" to base,
          "split_config.xxhdpi.apk" to xxhdpi,
          "split_config.de.apk" to de,
        )
        val cache = File(dir, "cache")
        val pool = java.util.concurrent.Executors.newFixedThreadPool(6)
        try {
          val results =
            (1..6)
              .map { pool.submit<SplitApks.Merged> { SplitApks.ensure(apkm, cache, sdk = 35) } }
              .map { it.get() }

          assertEquals(1, results.map { it.apk }.toSet().size)
          ZipFile(results.first().apk).use { assertNotNull(it.getEntry("resources.arsc")) }
          val leftovers =
            results.first().apk.parentFile.listFiles().orEmpty().map { it.name }.sorted()
          assertEquals(listOf("merge.lock", "merged.apk", "merged.txt"), leftovers)
        } finally {
          pool.shutdown()
        }
      }

      test("an apks picks the variant for the sdk and its install time modules") {
        val toc = message {
          // A variant for API 21+, and one for 33+.
          bytes(1, variant(minSdk = 21, "splits/base-master.apk", "splits/base-xxhdpi.apk"))
          bytes(
            1,
            message {
              bytes(1, targeting(33))
              bytes(2, apkSet(deliveryType = 1, "splits/base-master_2.apk", "splits/base-de_2.apk"))
              bytes(2, apkSet(deliveryType = 2, "splits/feature-master_2.apk"))
            },
          )
          // An install-time asset pack, and an on-demand one.
          bytes(3, assetSet(deliveryType = 1, "asset-slices/textures-master.apk"))
          bytes(3, assetSet(deliveryType = 2, "asset-slices/levels-master.apk"))
        }

        assertEquals(
          listOf(
            "splits/base-master_2.apk",
            "splits/base-de_2.apk",
            "asset-slices/textures-master.apk",
          ),
          SplitApks.apksPaths(toc, sdk = 36),
        )
        assertEquals(
          listOf(
            "splits/base-master.apk",
            "splits/base-xxhdpi.apk",
            "asset-slices/textures-master.apk",
          ),
          SplitApks.apksPaths(toc, sdk = 30),
        )
      }

      test("an apks variant that is a standalone apk is used alone") {
        val toc = message {
          bytes(
            1,
            message {
              bytes(1, targeting(21))
              bytes(
                2,
                message {
                  bytes(
                    2,
                    message {
                      string(2, "standalones/standalone.apk")
                      bytes(4, ByteArray(0))
                    },
                  )
                },
              )
            },
          )
        }

        assertEquals(listOf("standalones/standalone.apk"), SplitApks.apksPaths(toc, sdk = 36))
      }

      test("extract rejects backslash path traversal entries") {
        val bundle = File(dir, "traversal.xapk")
        ZipOutputStream(bundle.outputStream()).use { zip ->
          zip.putNextEntry(ZipEntry("""splits\..\..\evil.apk"""))
          zip.write(byteArrayOf(1, 2, 3))
          zip.closeEntry()
        }
        val work = File(dir, "work").apply { mkdirs() }
        assertFailsWith<SplitApks.Unsupported> { SplitApks.extract(bundle, work, sdk = 35) }
      }
    }
}

private class SplitApksFixture {
  val dir: File = Files.createTempDirectory("splits").toFile()

  fun fixture(name: String): File =
    File(dir, name).also { out ->
      javaClass.getResourceAsStream("/splits/$name")!!.use { input ->
        out.outputStream().use { input.copyTo(it) }
      }
    }

  val base by lazy { fixture("base.apk") }

  val xxhdpi by lazy { fixture("xxhdpi.apk") }

  val de by lazy { fixture("de.apk") }

  fun arsc(apk: File): ByteArray =
    ZipFile(apk).use { zip -> zip.getInputStream(zip.getEntry("resources.arsc")).readBytes() }

  // -----------------------------------------------------------------------------------------------
  fun variant(minSdk: Int, vararg paths: String) = message {
    bytes(1, targeting(minSdk))
    bytes(2, apkSet(deliveryType = 0, *paths))
  }

  fun targeting(minSdk: Int) = message {
    // VariantTargeting.sdk_version_targeting.value[].min.value
    bytes(1, message { bytes(1, message { bytes(1, message { varint(1, minSdk.toLong()) }) }) })
  }

  fun apkSet(deliveryType: Int, vararg paths: String) = message {
    bytes(1, message { if (deliveryType != 0) varint(6, deliveryType.toLong()) })
    for (path in paths) bytes(2, message { string(2, path) })
  }

  fun assetSet(deliveryType: Int, vararg paths: String) = message {
    bytes(1, message { varint(4, deliveryType.toLong()) })
    for (path in paths) bytes(2, message { string(2, path) })
  }

  fun message(build: ProtoWriter.() -> Unit): ByteArray =
    ProtoWriter().apply(build).out.toByteArray()

  fun zipOf(out: File, vararg entries: Pair<String, File>) {
    ZipOutputStream(out.outputStream()).use { zip ->
      for ((name, file) in entries) {
        zip.putNextEntry(ZipEntry(name))
        zip.write(file.readBytes())
        zip.closeEntry()
      }
    }
  }

  /** [from] with its entries, then those [extra] adds, as [to]. Signing files are dropped. */
  fun rewriteZip(from: File, to: File, extra: ZipBuilder.() -> Unit) {
    ZipFile(from).use { src ->
      ZipOutputStream(to.outputStream()).use { zip ->
        for (e in src.entries()) {
          if (e.name.startsWith("META-INF/")) continue
          zip.putNextEntry(ZipEntry(e.name))
          zip.write(src.getInputStream(e).readBytes())
          zip.closeEntry()
        }
        ZipBuilder(zip).extra()
      }
    }
  }

  fun centralDirectory(bytes: ByteArray): Int {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    for (i in bytes.size - 22 downTo 0) if (b.getInt(i) == 0x06054b50) return b.getInt(i + 16)
    error("no end of central directory")
  }

  /** Where [name]'s data starts: its local header's offset, past the header, name and extra. */
  fun dataOffset(bytes: ByteArray, name: String): Long {
    val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
    var cd = centralDirectory(bytes)
    while (b.getInt(cd) == 0x02014b50) {
      val nameLength = b.getShort(cd + 28).toInt() and 0xffff
      val extraLength = b.getShort(cd + 30).toInt() and 0xffff
      val commentLength = b.getShort(cd + 32).toInt() and 0xffff
      val local = b.getInt(cd + 42)
      if (String(bytes, cd + 46, nameLength) == name) {
        val localName = b.getShort(local + 26).toInt() and 0xffff
        val localExtra = b.getShort(local + 28).toInt() and 0xffff
        return (local + 30 + localName + localExtra).toLong()
      }
      cd += 46 + nameLength + extraLength + commentLength
    }
    error("no $name")
  }
}

private class ProtoWriter {
  val out = ByteArrayOutputStream()

  fun raw(v: Long) {
    var x = v
    while (true) {
      if (x and 0x7f.inv().toLong() == 0L) {
        out.write(x.toInt())
        return
      }
      out.write(((x and 0x7f) or 0x80).toInt())
      x = x ushr 7
    }
  }

  fun varint(field: Int, v: Long) {
    raw((field shl 3).toLong())
    raw(v)
  }

  fun bytes(field: Int, b: ByteArray) {
    raw(((field shl 3) or 2).toLong())
    raw(b.size.toLong())
    out.write(b)
  }

  fun string(field: Int, s: String) = bytes(field, s.toByteArray())
}

private class ZipBuilder(val zip: ZipOutputStream) {
  fun put(name: String, bytes: ByteArray) {
    zip.putNextEntry(ZipEntry(name))
    zip.write(bytes)
    zip.closeEntry()
  }
}
