package ee.schimke.composeai.cli

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class BionicLibrariesTest {

  @Test
  fun importsTheShimDefinesBindToItsLibcNeedAndTheRestToAnyDefinition() {
    val data = library()

    val result = BionicLibraries.rewrite(data, shim = setOf("__errno"))

    assertEquals(listOf("memcpy"), result.cleared)
    assertEquals(listOf("__errno"), result.kept)
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    // memcpy: VER_NDX_GLOBAL; __errno (was LIBC_N): LIBC's index; foo_fn (libfoo's) and strlen
    // (defined here) as they were.
    assertEquals(listOf(0, 1, 2, 4, 1), (0 until 5).map { buf.getShort(VERSYM + it * 2).toInt() })
    // Both needs on libc.so are weak; libfoo.so's is not.
    assertEquals(listOf(2, 2, 0), (0 until 3).map { buf.getShort(VERNAUX[it] + 4).toInt() })
  }

  @Test
  fun aDefinedSymbolIsTheShims() {
    assertEquals(setOf("strlen"), BionicLibraries.definedSymbols(library()))
  }

  @Test
  fun anApkIsReadiedOnceIntoADirectoryWithTheStandIns() {
    val root = Files.createTempDirectory("bionic").toFile()
    val standIns = File(root, "stand-ins").apply { mkdirs() }
    File(standIns, "libc.so").writeBytes(library())
    File(standIns, "libbionicloader.so").writeBytes(byteArrayOf(1))
    val apk = File(root, "app.apk")
    ZipOutputStream(apk.outputStream()).use { zip ->
      zip.putNextEntry(ZipEntry("lib/x86_64/libapp.so"))
      zip.write(library())
      zip.putNextEntry(ZipEntry("lib/arm64-v8a/libapp.so"))
      zip.write(byteArrayOf(2))
    }
    val logs = mutableListOf<String>()

    val dir =
      BionicLibraries.prepare(apk, standIns, File(root, "cache"), logs::add, "linux-x86_64")!!
    val again =
      BionicLibraries.prepare(apk, standIns, File(root, "cache"), logs::add, "linux-x86_64")

    assertEquals(dir, again)
    assertEquals(
      listOf(".complete", "libapp.so", "libbionicloader.so", "libc.so"),
      dir.list()!!.sorted(),
    )
    assertEquals(
      1,
      ByteBuffer.wrap(File(dir, "libapp.so").readBytes())
        .order(ByteOrder.LITTLE_ENDIAN)
        .getShort(VERSYM + 2)
        .toInt(),
    )
    assertTrue(logs.none { "only on Linux" in it }, logs.toString())
  }

  @Test
  fun anotherHostIsLoggedAndGetsNothing() {
    val logs = mutableListOf<String>()

    val dir =
      BionicLibraries.prepare(
        File("missing.apk"),
        File("none"),
        File("cache"),
        logs::add,
        "macos-arm64",
      )

    assertNull(dir)
    assertTrue("only on Linux x86_64" in logs.single(), logs.toString())
  }

  @Test
  fun aReactNativeApkOnLinuxX8664TakesTheDistributionsStandIns() {
    val root = Files.createTempDirectory("bionic").toFile()
    val bundled = File(root, "lib-bionic")
    fun apk(vararg entries: String) =
      File(root, "${entries.size}.apk").apply {
        ZipOutputStream(outputStream()).use { zip ->
          entries.forEach { zip.putNextEntry(ZipEntry(it)) }
        }
      }
    val reactNative = apk("lib/x86_64/libreactnative.so", "lib/x86_64/libappmodules.so")
    val other = apk("lib/x86_64/libfoo.so")
    val noEnv: (String) -> String? = { null }

    assertEquals(
      bundled,
      BionicLibraries.standInsFor(reactNative, noEnv, { bundled }, "linux-x86_64"),
    )
    assertNull(BionicLibraries.standInsFor(reactNative, noEnv, { bundled }, "macos-arm64"))
    assertNull(BionicLibraries.standInsFor(other, noEnv, { bundled }, "linux-x86_64"))
    assertNull(BionicLibraries.standInsFor(reactNative, { "off" }, { bundled }, "linux-x86_64"))
    assertEquals(
      File("/stand-ins"),
      BionicLibraries.standInsFor(other, { "/stand-ins" }, { bundled }, "linux-x86_64"),
    )
  }

  private companion object {
    const val DYNSTR = 0x100
    const val DYNSYM = 0x200
    const val VERSYM = 0x300
    const val VERNEED = 0x400
    val VERNAUX = listOf(VERNEED + 16, VERNEED + 32, VERNEED + 64)
    const val SECTIONS = 0x500

    /**
     * The parts of a bionic library [BionicLibraries.rewrite] reads: imports memcpy@LIBC and
     * __errno@LIBC_N from libc.so and foo_fn@FOO from libfoo.so, and defines strlen.
     */
    fun library(): ByteArray {
      val buf = ByteBuffer.allocate(SECTIONS + 5 * 64).order(ByteOrder.LITTLE_ENDIAN)
      buf.putInt(0, 0x464c457f).put(4, 2).put(5, 1)
      buf.putLong(0x28, SECTIONS.toLong()).putShort(0x3A, 64).putShort(0x3C, 5)

      val strings = ByteArrayOutputStream().apply { write(0) }
      fun str(s: String): Int = strings.size().also { strings.write("$s\u0000".toByteArray()) }
      val libc = str("libc.so")
      val libcVersion = str("LIBC")
      val libcN = str("LIBC_N")
      val libfoo = str("libfoo.so")
      val foo = str("FOO")
      val symbols =
        listOf(str("memcpy") to 0, str("__errno") to 0, str("foo_fn") to 0, str("strlen") to 9)
      strings.toByteArray().forEachIndexed { i, b -> buf.put(DYNSTR + i, b) }

      symbols.forEachIndexed { i, (name, shndx) ->
        val at = DYNSYM + (i + 1) * 24
        buf.putInt(at, name).putShort(at + 6, shndx.toShort())
      }
      listOf(0, 2, 3, 4, 1).forEachIndexed { i, v -> buf.putShort(VERSYM + i * 2, v.toShort()) }

      // libc.so: LIBC (2), LIBC_N (3); then libfoo.so: FOO (4).
      buf.putShort(VERNEED, 1).putShort(VERNEED + 2, 2).putInt(VERNEED + 4, libc)
      buf.putInt(VERNEED + 8, 16).putInt(VERNEED + 12, 48)
      buf
        .putShort(VERNAUX[0] + 6, 2)
        .putInt(VERNAUX[0] + 8, libcVersion)
        .putInt(VERNAUX[0] + 12, 16)
      buf.putShort(VERNAUX[1] + 6, 3).putInt(VERNAUX[1] + 8, libcN)
      buf.putShort(VERNEED + 48, 1).putShort(VERNEED + 50, 1).putInt(VERNEED + 52, libfoo)
      buf.putInt(VERNEED + 56, 16)
      buf.putShort(VERNAUX[2] + 6, 4).putInt(VERNAUX[2] + 8, foo)

      fun section(i: Int, type: Int, offset: Int, size: Int, link: Int = 0) {
        val at = SECTIONS + i * 64
        buf.putInt(at + 4, type).putLong(at + 24, offset.toLong()).putLong(at + 32, size.toLong())
        buf.putInt(at + 40, link)
      }
      section(1, 3, DYNSTR, strings.size())
      section(2, 11, DYNSYM, 5 * 24, link = 1)
      section(3, 0x6FFFFFFF, VERSYM, 5 * 2, link = 2)
      section(4, 0x6FFFFFFE, VERNEED, 64, link = 1)
      return buf.array()
    }
  }
}
