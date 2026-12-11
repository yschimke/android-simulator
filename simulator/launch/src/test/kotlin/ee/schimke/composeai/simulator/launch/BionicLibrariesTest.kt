package ee.schimke.composeai.simulator.launch

import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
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
  fun aHostedLauncherReadiesAReactNativeApkFromTheDistributionsStandIns() {
    val root = Files.createTempDirectory("bionic").toFile()
    val home = File(root, "android-simulator")
    File(home, BionicLibraries.SIDECAR).apply {
      mkdirs()
      File(this, "libc.so").writeBytes(library())
      File(this, "libbionicloader.so").writeBytes(byteArrayOf(1))
    }
    fun apk(name: String, library: String) =
      File(root, name).also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
          zip.putNextEntry(ZipEntry("lib/x86_64/$library"))
          zip.write(library())
        }
      }
    val reactNative = apk("rn.apk", "libreactnative.so")
    val host = AppSimulatorHost(home = home, cacheDir = File(root, "cache/simulator"))
    val noEnv: (String) -> String? = { null }
    val logs = mutableListOf<String>()

    val natives =
      AppSimulatorLauncher.bionicNatives(host, reactNative, noEnv, logs::add, "linux-x86_64")!!

    val dir = natives.dirs.single()
    // Beside the converted-APK cache, under the root a pooled jail binds.
    assertEquals(File(root, "cache/host-natives/bionic").absoluteFile, dir.parentFile)
    assertEquals(
      mapOf(
        BionicLibraries.PROPERTY to dir.absolutePath,
        BionicLibraries.JNA_LIBRARY_PATH to dir.absolutePath,
      ),
      natives.properties,
    )
    assertTrue(File(dir, "libreactnative.so").isFile, dir.list()!!.toList().toString())
    // Any other APK, another host, the route turned off or no stand-ins: none.
    assertNull(
      AppSimulatorLauncher.bionicNatives(
        host,
        apk("other.apk", "libapp.so"),
        noEnv,
        logs::add,
        "linux-x86_64",
      ),
    )
    assertNull(
      AppSimulatorLauncher.bionicNatives(host, reactNative, noEnv, logs::add, "macos-arm64"),
    )
    assertNull(
      AppSimulatorLauncher.bionicNatives(host, reactNative, { "off" }, logs::add, "linux-x86_64"),
    )
    assertNull(
      AppSimulatorLauncher.bionicNatives(
        AppSimulatorHost(home = File(root, "empty"), cacheDir = File(root, "cache/simulator")),
        reactNative,
        noEnv,
        logs::add,
        "linux-x86_64",
      ),
    )
  }

  @Test
  fun aHostedLauncherReadiesAnAppsOwnLibrariesNoHostBuildStandsIn() {
    val root = Files.createTempDirectory("bionic").toFile()
    val home = File(root, "android-simulator")
    File(home, BionicLibraries.SIDECAR).apply {
      mkdirs()
      File(this, "libc.so").writeBytes(library())
      File(this, "libbionicloader.so").writeBytes(byteArrayOf(1))
    }
    val apk =
      File(root, "app.apk").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
          for (name in listOf("libgdx.so", "libktx.so")) {
            zip.putNextEntry(ZipEntry("lib/x86_64/$name"))
            zip.write(library())
          }
        }
      }
    val host = AppSimulatorHost(home = home, cacheDir = File(root, "cache/simulator"))
    val noEnv: (String) -> String? = { null }
    val logs = mutableListOf<String>()

    val natives =
      AppSimulatorLauncher.restNatives(
        host,
        apk,
        skip = setOf("libgdx.so"),
        env = noEnv,
        log = logs::add,
        platform = "linux-x86_64",
      )!!

    val dir = natives.dirs.single()
    assertEquals(File(root, "cache/host-natives/bionic").absoluteFile, dir.parentFile)
    assertEquals(
      mapOf(
        BionicLibraries.PROPERTY to dir.absolutePath,
        BionicLibraries.JNA_LIBRARY_PATH to dir.absolutePath,
      ),
      natives.properties,
    )
    // The host build's library is left to it; the app's own is readied.
    assertTrue(File(dir, "libktx.so").isFile, dir.list()!!.toList().toString())
    assertFalse(File(dir, "libgdx.so").exists())
    // Another host, the route off or naming stand-ins (the React Native route then decides), no
    // stand-ins, or nothing left to ready: none.
    assertNull(
      AppSimulatorLauncher.restNatives(host, apk, emptySet(), noEnv, logs::add, "macos-arm64"),
    )
    assertNull(
      AppSimulatorLauncher.restNatives(host, apk, emptySet(), { "off" }, logs::add, "linux-x86_64"),
    )
    assertNull(
      AppSimulatorLauncher.restNatives(
        host,
        apk,
        emptySet(),
        { "/stand-ins" },
        logs::add,
        "linux-x86_64",
      ),
    )
    assertNull(
      AppSimulatorLauncher.restNatives(
        AppSimulatorHost(home = File(root, "empty"), cacheDir = File(root, "cache/simulator")),
        apk,
        emptySet(),
        noEnv,
        logs::add,
        "linux-x86_64",
      ),
    )
    assertNull(
      AppSimulatorLauncher.restNatives(
        host,
        apk,
        setOf("libgdx.so", "libktx.so"),
        noEnv,
        logs::add,
        "linux-x86_64",
      ),
    )
  }

  @Test
  fun aLaunchWithItsOwnLibraryPathTakesNoRoute() {
    val root = Files.createTempDirectory("bionic").toFile()
    val home = File(root, "android-simulator")
    File(home, BionicLibraries.SIDECAR).apply {
      mkdirs()
      File(this, "libc.so").writeBytes(library())
      File(this, "libbionicloader.so").writeBytes(byteArrayOf(1))
    }
    val apk =
      File(root, "rn.apk").also { file ->
        ZipOutputStream(file.outputStream()).use { zip ->
          zip.putNextEntry(ZipEntry("lib/x86_64/libreactnative.so"))
          zip.write(library())
        }
      }
    val host = AppSimulatorHost(home = home, cacheDir = File(root, "cache/simulator"))

    val natives =
      AppSimulatorLauncher.hostNatives(
        host,
        apk,
        AppSimulatorLaunch.DEFAULT_SDK,
        mapOf("java.library.path" to "/opt/natives"),
      )

    assertEquals(HostNatives.Resolution.NONE, natives)
    assertFalse(File(root, "cache/host-natives/bionic").exists())
  }

  @Test
  fun librariesAHostBuildStandsInForAreLeftOut() {
    val root = Files.createTempDirectory("bionic").toFile()
    val standIns = File(root, "stand-ins").apply { mkdirs() }
    File(standIns, "libc.so").writeBytes(library())
    File(standIns, "libbionicloader.so").writeBytes(byteArrayOf(1))
    fun apk(name: String, vararg libraries: String) =
      File(root, name).apply {
        ZipOutputStream(outputStream()).use { zip ->
          for (lib in libraries) {
            zip.putNextEntry(ZipEntry("lib/x86_64/$lib"))
            zip.write(library())
          }
        }
      }
    val cache = File(root, "cache")

    val dir =
      BionicLibraries.prepare(
        apk("mixed.apk", "libgdx.so", "libsgtatham.so"),
        standIns,
        cache,
        {},
        "linux-x86_64",
        skip = setOf("libgdx.so"),
      )!!
    val none =
      BionicLibraries.prepare(
        apk("served.apk", "libgdx.so"),
        standIns,
        cache,
        {},
        "linux-x86_64",
        skip = setOf("libgdx.so"),
      )

    assertTrue(File(dir, "libsgtatham.so").isFile)
    assertFalse(File(dir, "libgdx.so").exists())
    assertNull(none)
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

  @Test
  fun theRestOfAnyApkTakesTheDistributionsStandInsOnLinuxX8664() {
    val bundled = File("lib-bionic")
    val noEnv: (String) -> String? = { null }

    assertEquals(bundled, BionicLibraries.standInsForRest(noEnv, { bundled }, "linux-x86_64"))
    assertNull(BionicLibraries.standInsForRest(noEnv, { bundled }, "macos-arm64"))
    assertNull(BionicLibraries.standInsForRest(noEnv, { null }, "linux-x86_64"))
    // Off, or every library bionic (standInsFor decides): no second route.
    assertNull(BionicLibraries.standInsForRest({ "off" }, { bundled }, "linux-x86_64"))
    assertNull(BionicLibraries.standInsForRest({ "/stand-ins" }, { bundled }, "linux-x86_64"))
  }

  @Test
  fun packedRelocationsBecomeAPlainTableInANewSegment() {
    val data = packedLibrary()

    val out = BionicLibraries.unpackRelocations(data)!!

    val buf = ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN)
    // The note's header is now a read-only PT_LOAD of the table, past the other's 0x5000.
    val note = 0x40 + 2 * 56
    assertEquals(listOf(1, 4), listOf(buf.getInt(note), buf.getInt(note + 4)))
    assertEquals(listOf(0x4000L, 0x8000L, 96L), listOf(8, 16, 32).map { buf.getLong(note + it) })
    // DT_RELA at it, DT_RELASZ its size; DT_RELAENT untouched.
    assertEquals(
      listOf(7L, 0x8000L, 8L, 96L, 9L, 24L),
      (0 until 6).map { buf.getLong(0x800 + it * 8) },
    )
    val relocations =
      (0 until 4).map { i -> (0 until 3).map { buf.getLong(0x4000 + i * 24 + it * 8) } }
    assertEquals(
      listOf(
        listOf(0x2008L, 8L, 0x100L),
        listOf(0x2010L, 8L, 0x110L),
        listOf(0x2018L, 8L, 0xf0L),
        listOf(0x1f00L, (3L shl 32) or 6L, 0L),
      ),
      relocations,
    )
    assertNull(BionicLibraries.unpackRelocations(out))
  }

  @Test
  fun trailingNullConstructorsNoRelocationFillsAreDropped() {
    // INIT_ARRAY at 0x2000: [0x1000, 0 filled by a relocation, 0, -1]; FINI_ARRAY at 0x2100: [0].
    val buf = ByteBuffer.allocate(0x3000).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(0, 0x464c457f).put(4, 2).put(5, 1)
    buf.putLong(0x20, 0x40).putShort(0x36, 56).putShort(0x38, 2)
    buf
      .putInt(0x40, 1)
      .putLong(0x48, 0)
      .putLong(0x50, 0)
      .putLong(0x60, 0x3000)
      .putLong(0x68, 0x3000)
    buf.putInt(0x78, 2).putLong(0x80, 0x800).putLong(0x88, 0x800).putLong(0x98, 112)
    listOf(25L, 0x2000L, 27L, 32L, 26L, 0x2100L, 28L, 8L, 7L, 0x1800L, 8L, 24L, 0L, 0L)
      .forEachIndexed { i, v -> buf.putLong(0x800 + i * 8, v) }
    buf.putLong(0x2000, 0x1000).putLong(0x2008, 0).putLong(0x2010, 0).putLong(0x2018, -1)
    buf.putLong(0x1800, 0x2008).putLong(0x1808, 8).putLong(0x1810, 0x1010)
    val data = buf.array()

    assertTrue(BionicLibraries.dropNullConstructors(data))

    val out = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    // The relocated 0 stays, and the entry before it; the 0 and -1 after it go. FINI_ARRAY empties.
    assertEquals(16L, out.getLong(0x800 + 3 * 8))
    assertEquals(0L, out.getLong(0x800 + 7 * 8))
    assertFalse(BionicLibraries.dropNullConstructors(data))
  }

  @Test
  fun destructorsAreDropped() {
    // INIT_ARRAY at 0x2000: [0x1000]; FINI_ARRAY at 0x2100: [0x1100, 0x1200], both real.
    val buf = ByteBuffer.allocate(0x3000).order(ByteOrder.LITTLE_ENDIAN)
    buf.putInt(0, 0x464c457f).put(4, 2).put(5, 1)
    buf.putLong(0x20, 0x40).putShort(0x36, 56).putShort(0x38, 2)
    buf
      .putInt(0x40, 1)
      .putLong(0x48, 0)
      .putLong(0x50, 0)
      .putLong(0x60, 0x3000)
      .putLong(0x68, 0x3000)
    buf.putInt(0x78, 2).putLong(0x80, 0x800).putLong(0x88, 0x800).putLong(0x98, 80)
    listOf(25L, 0x2000L, 27L, 8L, 26L, 0x2100L, 28L, 16L, 0L, 0L).forEachIndexed { i, v ->
      buf.putLong(0x800 + i * 8, v)
    }
    buf.putLong(0x2000, 0x1000).putLong(0x2100, 0x1100).putLong(0x2108, 0x1200)
    val data = buf.array()

    assertTrue(BionicLibraries.dropNullConstructors(data))

    val out = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    assertEquals(8L, out.getLong(0x800 + 3 * 8))
    assertEquals(0L, out.getLong(0x800 + 7 * 8))
    assertFalse(BionicLibraries.dropNullConstructors(data))
  }

  private companion object {
    /**
     * A library with a PT_LOAD of 0x5000 bytes, PT_DYNAMIC and PT_NOTE, whose dynamic section has
     * APS2 relocations: a group of three relative ones by offset delta with addend deltas, then one
     * GLOB_DAT of symbol 3 at a negative offset delta, without an addend.
     */
    fun packedLibrary(): ByteArray {
      val buf = ByteBuffer.allocate(0x1000).order(ByteOrder.LITTLE_ENDIAN)
      buf.putInt(0, 0x464c457f).put(4, 2).put(5, 1)
      buf.putLong(0x20, 0x40).putShort(0x36, 56).putShort(0x38, 3)
      fun header(i: Int, type: Int, offset: Long, vaddr: Long, size: Long) {
        val at = 0x40 + i * 56
        buf.putInt(at, type).putLong(at + 8, offset).putLong(at + 16, vaddr)
        buf.putLong(at + 32, size).putLong(at + 40, size)
      }
      header(0, 1, 0, 0, 0x5000)
      header(1, 2, 0x800, 0x800, 64)
      header(2, 4, 0x200, 0x200, 16)

      fun sleb(v: Long): List<Int> {
        val bytes = mutableListOf<Int>()
        var value = v
        while (true) {
          val b = (value and 0x7f).toInt()
          value = value shr 7
          val done = (value == 0L && b and 0x40 == 0) || (value == -1L && b and 0x40 != 0)
          bytes += if (done) b else b or 0x80
          if (done) return bytes
        }
      }
      val stream =
        "APS2".map { it.code } +
          listOf(4L, 0x2000L, 3L, 2L or 1L or 8L, 8L, 8L, 0x100L, 0x10L, -0x20L, 1L, 0L, -0x118L)
            .flatMap(::sleb) +
          sleb((3L shl 32) or 6L)
      stream.forEachIndexed { i, b -> buf.put(0x400 + i, b.toByte()) }

      listOf(0x60000011L, 0x400L, 0x60000012L, stream.size.toLong(), 9L, 24L, 0L, 0L)
        .forEachIndexed { i, v -> buf.putLong(0x800 + i * 8, v) }
      return buf.array()
    }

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
