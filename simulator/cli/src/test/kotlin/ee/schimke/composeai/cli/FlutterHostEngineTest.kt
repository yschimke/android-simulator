package ee.schimke.composeai.cli

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.FlutterEngines
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

val FlutterHostEngineTest by testSuite {
  testFixture { FlutterHostEngineFixture() } asContextForEach
    {
      test("revisions are the whole forty hex strings") {
        val bytes =
          ("junk\u0000$other\u0000more\u0000${revision}\u0000" +
              // Not whole: 41 hex characters, then one with a non-terminator after it.
              "a$revision\u0000${revision}x\u0000$other\u0000")
            .toByteArray(Charsets.US_ASCII)

        assertEquals(listOf(other, revision), FlutterHostEngine.revisions(bytes))
      }

      test("icu data is what its dynamic symbols name") {
        assertContentEquals(icu, FlutterHostEngine.icuData(library()))
      }

      test("a library without icu symbols has none") {
        assertNull(FlutterHostEngine.icuData("not an ELF".toByteArray()))
      }

      test("an engine is fetched for the apks revision once and cached") {
        val root = Files.createTempDirectory("flutter-host").toFile()
        try {
          val apk = apk(root)
          val shim = File(root, "lib-flutter").apply { mkdirs() }
          File(shim, "libflutter.so").writeText("shim")
          val fetched = mutableListOf<String>()
          val fetcher = HostNativesProvision.Fetcher { url, dest ->
            fetched += url
            // Only the engine's own revision is published.
            if (!url.contains(revision)) error("HTTP 404")
            ZipOutputStream(dest.outputStream()).use { zip ->
              zip.putNextEntry(ZipEntry("libflutter_engine.so"))
              zip.write("engine".toByteArray())
              zip.closeEntry()
            }
          }
          val cache = File(root, "cache")

          val host =
            FlutterHostEngine.prepare(
              apk,
              cache,
              fetcher,
              noNetwork = false,
              log = {},
              env = { null },
              bundled = { shim },
              platform = "linux-x86_64",
            )

          assertNotNull(host)
          assertEquals(shim, host.shimDir)
          assertEquals(File(cache, "flutter/$revision"), host.engineDir)
          assertEquals("engine", File(host.engineDir, "libflutter_engine.so").readText())
          assertContentEquals(icu, File(host.engineDir, "icudtl.dat").readBytes())
          assertEquals(
            listOf(
              "https://storage.googleapis.com/flutter_infra_release/flutter/$other/linux-x64/linux-x64-embedder.zip",
              "https://storage.googleapis.com/flutter_infra_release/flutter/$revision/linux-x64/linux-x64-embedder.zip",
            ),
            fetched,
          )

          // Offline, from the cache.
          val again =
            FlutterHostEngine.prepare(
              apk,
              cache,
              { _, _ -> error("no network") },
              noNetwork = true,
              log = {},
              env = { null },
              bundled = { shim },
              platform = "linux-x86_64",
            )
          assertEquals(host, again)
        } finally {
          root.deleteRecursively()
        }
      }

      test("no engine off the route or for an app without flutter") {
        val root = Files.createTempDirectory("flutter-host").toFile()
        try {
          val apk = apk(root)
          val shim = File(root, "lib-flutter").apply { mkdirs() }
          File(shim, "libflutter.so").writeText("shim")
          val logs = mutableListOf<String>()
          fun prepare(apk: File, env: String?, platform: String) =
            FlutterHostEngine.prepare(
              apk,
              File(root, "cache"),
              { _, _ -> error("unexpected fetch") },
              noNetwork = false,
              log = { logs += it },
              env = { if (it == FlutterHostEngine.ENV) env else null },
              bundled = { shim },
              platform = platform,
            )

          assertNull(prepare(apk, "off", "linux-x86_64"))
          assertNull(prepare(apk, null, "macos-arm64"))
          assertTrue(logs.single().contains("Linux x86_64 only"))
          val plain = File(root, "plain.apk")
          ZipOutputStream(plain.outputStream()).use { zip ->
            zip.putNextEntry(ZipEntry("classes.dex"))
            zip.closeEntry()
          }
          assertNull(prepare(plain, null, "linux-x86_64"))
          logs.clear()
          assertNull(prepare(apk(root, debug = false), null, "linux-x86_64"))
          assertTrue(logs.single().contains("debug builds only"))
          // A directory of its own: the engine there, the shim from the distribution.
          val engine = File(root, "engine").apply { mkdirs() }
          File(engine, "libflutter_engine.so").writeText("engine")
          assertEquals(
            FlutterHostEngine.Host(shim, engine),
            prepare(apk, engine.path, "linux-x86_64"),
          )
        } finally {
          root.deleteRecursively()
        }
      }

      test("a revision alone is provisioned with icu from its artifacts") {
        val root = Files.createTempDirectory("flutter-host").toFile()
        try {
          val fetched = mutableListOf<String>()
          val fetcher = HostNativesProvision.Fetcher { url, dest ->
            fetched += url
            val (name, content) =
              if (url.endsWith("/linux-x64-embedder.zip")) "libflutter_engine.so" to "engine"
              else "icudtl.dat" to "icu from artifacts"
            ZipOutputStream(dest.outputStream()).use { zip ->
              zip.putNextEntry(ZipEntry(name))
              zip.write(content.toByteArray())
              zip.closeEntry()
            }
          }
          val dir = File(root, "host-natives")

          val engine = FlutterHostEngine.provision(listOf(revision), dir, fetcher, log = {})

          assertEquals(File(dir, "flutter/$revision"), engine)
          assertEquals("engine", File(engine, "libflutter_engine.so").readText())
          assertEquals("icu from artifacts", File(engine, "icudtl.dat").readText())
          val base =
            "https://storage.googleapis.com/flutter_infra_release/flutter/$revision/linux-x64"
          assertEquals(listOf("$base/linux-x64-embedder.zip", "$base/artifacts.zip"), fetched)
          // Already there: nothing fetched.
          assertEquals(
            engine,
            FlutterHostEngine.provision(listOf(revision), dir, { _, _ -> error("fetched") }),
          )
          assertEquals(engine, FlutterEngines.completed(dir, listOf(other, revision)))
        } finally {
          root.deleteRecursively()
        }
      }

      test("an offline launch uses the provisioned directory") {
        val root = Files.createTempDirectory("flutter-host").toFile()
        try {
          val apk = apk(root)
          val shim = File(root, "lib-flutter").apply { mkdirs() }
          File(shim, "libflutter.so").writeText("shim")
          val provisioned = File(root, "host-natives")
          val engine = File(provisioned, "flutter/$revision").apply { mkdirs() }
          for (name in listOf("libflutter_engine.so", "icudtl.dat", ".complete")) {
            File(engine, name).writeText(name)
          }

          val host =
            FlutterHostEngine.prepare(
              apk,
              File(root, "cache"),
              { _, _ -> error("no network") },
              noNetwork = true,
              log = {},
              env = {
                if (it == HostNativesProvision.HOST_NATIVES_DIR_ENV) provisioned.path else null
              },
              bundled = { shim },
              platform = "linux-x86_64",
            )

          assertEquals(FlutterHostEngine.Host(shim, engine), host)
        } finally {
          root.deleteRecursively()
        }
      }
    }
}

private class FlutterHostEngineFixture {
  val revision = "243fd893673d44defeb76ee3f6d310a5f386b419"

  val other = "0e5d8d1be81b22f5529a41cf4810dd89b63527ba"

  val icu = "ICU data, as linked into libflutter.so".toByteArray()

  fun apk(root: File, debug: Boolean = true): File {
    val apk = File(root, if (debug) "app.apk" else "app-release.apk")
    ZipOutputStream(apk.outputStream()).use { zip ->
      if (debug) {
        zip.putNextEntry(ZipEntry(FlutterHostEngine.KERNEL))
        zip.closeEntry()
      }
      zip.putNextEntry(ZipEntry("lib/arm64-v8a/libflutter.so"))
      zip.write(library())
      zip.closeEntry()
      zip.putNextEntry(ZipEntry("lib/x86_64/libflutter.so"))
      zip.write(library())
      zip.closeEntry()
    }
    return apk
  }

  /**
   * A minimal ELF64 library: a data section at address 0x1000 holding the revisions and [icu], and
   * the dynamic symbols that name [icu]'s start and size.
   */
  fun library(): ByteArray {
    val strings = "\u0000_binary_icudtl_dat_start\u0000_binary_icudtl_dat_size\u0000"
    val payload = ByteArrayOutputStream()
    payload.write("\u0000$other\u0000$revision\u0000".toByteArray(Charsets.US_ASCII))
    val icuAt = payload.size()
    payload.write(icu)
    val data = payload.toByteArray()
    val dataOffset = 64
    val strOffset = dataOffset + data.size
    val symOffset = strOffset + strings.length
    val symSize = 3 * 24
    val shOffset = symOffset + symSize
    val buf = ByteBuffer.allocate(shOffset + 4 * 64).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(0, 0x464C457F)
    buf.put(4, 2) // ELFCLASS64
    buf.put(5, 1) // little-endian
    buf.putLong(0x28, shOffset.toLong())
    buf.putShort(0x3A, 64)
    buf.putShort(0x3C, 4)
    buf.position(dataOffset)
    buf.put(data)
    buf.put(strings.toByteArray(Charsets.US_ASCII))
    fun symbol(at: Int, name: Int, value: Long) {
      buf.putInt(at, name)
      buf.putLong(at + 8, value)
    }
    symbol(symOffset + 24, 1, 0x1000L + icuAt)
    symbol(symOffset + 48, 1 + "_binary_icudtl_dat_start".length + 1, icu.size.toLong())
    fun section(index: Int, type: Int, addr: Long, offset: Int, size: Int, link: Int) {
      val at = shOffset + index * 64
      buf.putInt(at + 4, type)
      buf.putLong(at + 16, addr)
      buf.putLong(at + 24, offset.toLong())
      buf.putLong(at + 32, size.toLong())
      buf.putInt(at + 40, link)
    }
    section(1, 1, 0x1000, dataOffset, data.size, 0)
    section(2, 3, 0, strOffset, strings.length, 0)
    section(3, 11, 0, symOffset, symSize, 2)
    return buf.array()
  }
}
