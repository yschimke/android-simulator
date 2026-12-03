package ee.schimke.composeai.cli

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.ZipFile

/**
 * An APK's own x86_64 native libraries, readied for glibc's dynamic linker, in place of host builds
 * (`docs/design/SIMULATOR_BIONIC.md`). Opt-in and Linux x86_64 only: [ENV] names the directory
 * `host-natives/bionic/build.sh` built the stand-ins into (`libc.so` and the platform libraries).
 *
 * [prepare] copies the stand-ins and the APK's `lib/x86_64/` libraries into a directory cached by
 * both, rewriting each library's symbol versions ([rewrite]) so that what the stand-in `libc.so`
 * defines binds to it and the rest to glibc. The simulator gets the directory as its
 * `java.library.path` and as [PROPERTY], which has `SoLoaderHost` load every library in it
 * `RTLD_DEEPBIND` and in dependency order.
 */
object BionicLibraries {
  /** The stand-ins' directory (`host-natives/bionic/build.sh <dir>`): turns this route on. */
  const val ENV = "ANDROID_SIMULATOR_BIONIC"

  /** `SoLoaderHost.BIONIC_DIR`. */
  const val PROPERTY = "composeai.simulator.bionic.dir"

  /** Bumped when [rewrite] changes what it writes, so cached directories are rebuilt. */
  internal const val STAMP = "bionic-1"

  private const val ABI_DIR = "lib/x86_64/"
  private const val SHT_DYNSYM = 11
  private const val SHT_GNU_VERNEED = 0x6FFFFFFE
  private const val SHT_GNU_VERSYM = 0x6FFFFFFF
  private const val VER_FLG_WEAK = 0x2
  private const val VER_NDX_GLOBAL = 1
  private val BIONIC = setOf("libc.so", "libm.so", "libdl.so")

  /** The glibc libraries an import that the shim does not define must be found in. */
  private val GLIBC = listOf("libc.so.6", "libm.so.6")
  private val GLIBC_DIRS =
    listOf("/lib/x86_64-linux-gnu", "/usr/lib/x86_64-linux-gnu", "/lib64", "/usr/lib64")

  /** The stand-ins' directory when [ENV] turns the route on, else null. */
  fun standIns(env: (String) -> String? = System::getenv): File? =
    env(ENV)?.takeIf { it.isNotBlank() }?.let(::File)

  /**
   * The readied directory for [apk], or null (logged) when this host or APK cannot take the route:
   * not Linux x86_64, no x86_64 libraries in the APK, or the stand-ins missing.
   */
  fun prepare(
    apk: File,
    standIns: File,
    cacheRoot: File,
    log: (String) -> Unit = { System.err.println(it) },
    platform: String? = HostNativesProvision.currentPlatformToken(),
  ): File? {
    if (platform != "linux-x86_64") {
      log("bionic: $ENV is set, but the APK's own libraries run only on Linux x86_64 ($platform)")
      return null
    }
    val shim = File(standIns, "libc.so")
    if (!shim.isFile || !File(standIns, "libbionicloader.so").isFile) {
      log("bionic: $standIns has no stand-ins (host-natives/bionic/build.sh builds them)")
      return null
    }
    ZipFile(apk).use { zip ->
      val libraries =
        zip
          .entries()
          .asSequence()
          .filter { !it.isDirectory && it.name.startsWith(ABI_DIR) && it.name.endsWith(".so") }
          .filter { '/' !in it.name.removePrefix(ABI_DIR) }
          .sortedBy { it.name }
          .toList()
      if (libraries.isEmpty()) return null
      val standInFiles =
        standIns.listFiles { f -> f.isFile && f.name.endsWith(".so") }!!.sortedBy { it.name }
      val key =
        MessageDigest.getInstance("SHA-256").run {
          update(STAMP.toByteArray())
          for (lib in libraries) update("${lib.name}:${lib.crc}:${lib.size}\n".toByteArray())
          for (f in standInFiles) update(f.readBytes())
          digest().joinToString("") { "%02x".format(it) }.take(32)
        }
      val dir = File(cacheRoot, "bionic/$key")
      if (File(dir, ".complete").isFile) return dir
      val work = File(cacheRoot, "bionic/.tmp-${UUID.randomUUID()}")
      work.mkdirs()
      try {
        for (f in standInFiles) f.copyTo(File(work, f.name), overwrite = true)
        val keep = definedSymbols(shim.readBytes())
        val glibc = glibcSymbols()
        val missing = sortedSetOf<String>()
        for (entry in libraries) {
          val data = zip.getInputStream(entry).use { it.readBytes() }
          val result = rewrite(data, keep)
          if (glibc != null) missing += result.cleared.filter { it !in glibc }
          File(work, entry.name.removePrefix(ABI_DIR)).writeBytes(data)
        }
        if (missing.isNotEmpty()) {
          log(
            "bionic: ${missing.size} C library imports neither glibc nor the stand-in libc.so " +
              "defines; a call to one fails: ${missing.take(20).joinToString(", ")}" +
              if (missing.size > 20) ", ..." else "",
          )
        }
        File(work, ".complete").writeText("")
        dir.parentFile.mkdirs()
        try {
          Files.move(work.toPath(), dir.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: java.nio.file.FileSystemException) {
          // Another launch readied it first.
          if (!File(dir, ".complete").isFile) throw e
        }
        return dir
      } finally {
        work.deleteRecursively()
      }
    }
  }

  /** What one library's [rewrite] did: the imports bound to glibc's and to the shim's. */
  data class Rewrite(val cleared: List<String>, val kept: List<String>)

  /**
   * Edits [data], an x86_64 bionic library, in place (`.gnu.version` and `.gnu.version_r` only):
   * - an import from libc.so, libm.so or libdl.so that [shim] does not define has its version
   *   cleared, so it binds to glibc's own definition;
   * - one the shim defines is pointed at the library's `LIBC` need on libc.so, the version the
   *   shim's definitions carry;
   * - every version need on those three is made weak, so one the shim does not define (`LIBC_N`) is
   *   no error.
   */
  fun rewrite(data: ByteArray, shim: Set<String>): Rewrite {
    val elf = Elf(data)
    val dynsym = elf.section(SHT_DYNSYM)
    val versym = elf.section(SHT_GNU_VERSYM)
    val verneed = elf.section(SHT_GNU_VERNEED)
    if (dynsym == null || versym == null || verneed == null)
      return Rewrite(emptyList(), emptyList())
    val strtab = elf.sections[dynsym.link]
    val buf = elf.buf

    val versions = HashMap<Int, String>() // version index -> the file it is needed from
    var libcIndex: Int? = null
    var at = verneed.offset.toInt()
    while (true) {
      val count = buf.getShort(at + 2).toInt() and 0xffff
      val file = elf.string(strtab, buf.getInt(at + 4))
      var aux = at + buf.getInt(at + 8)
      for (i in 0 until count) {
        val flags = buf.getShort(aux + 4).toInt() and 0xffff
        val index = buf.getShort(aux + 6).toInt() and 0xffff
        val name = elf.string(strtab, buf.getInt(aux + 8))
        versions[index] = file
        if (file in BIONIC) {
          buf.putShort(aux + 4, (flags or VER_FLG_WEAK).toShort())
          if (file == "libc.so" && name == "LIBC") libcIndex = index
        }
        val next = buf.getInt(aux + 12)
        if (next == 0) break
        aux += next
      }
      val next = buf.getInt(at + 12)
      if (next == 0) break
      at += next
    }

    val cleared = mutableListOf<String>()
    val kept = mutableListOf<String>()
    for (i in 1 until (dynsym.size / 24).toInt()) {
      val sym = (dynsym.offset + i * 24L).toInt()
      val slot = (versym.offset + i * 2L).toInt()
      if (buf.getShort(sym + 6).toInt() != 0) continue // defined here
      val file = versions[buf.getShort(slot).toInt() and 0x7fff] ?: continue
      if (file !in BIONIC) continue
      val name = elf.string(strtab, buf.getInt(sym))
      if (name in shim) {
        val index =
          libcIndex ?: error("$name is the shim's, and no LIBC need on libc.so to bind it at")
        buf.putShort(slot, index.toShort())
        kept += name
      } else {
        buf.putShort(slot, VER_NDX_GLOBAL.toShort())
        cleared += name
      }
    }
    return Rewrite(cleared, kept)
  }

  /** The names an ELF shared object defines (its exports). */
  internal fun definedSymbols(data: ByteArray): Set<String> {
    val elf = Elf(data)
    val dynsym = elf.section(SHT_DYNSYM) ?: return emptySet()
    val strtab = elf.sections[dynsym.link]
    val names = HashSet<String>()
    for (i in 1 until (dynsym.size / 24).toInt()) {
      val sym = (dynsym.offset + i * 24L).toInt()
      if (elf.buf.getShort(sym + 6).toInt() != 0) names += elf.string(strtab, elf.buf.getInt(sym))
    }
    return names
  }

  /** What this host's glibc (libc and libm) defines, or null when it is not found. */
  private fun glibcSymbols(): Set<String>? {
    val files = GLIBC.map { name ->
      GLIBC_DIRS.map { File(it, name) }.firstOrNull(File::isFile) ?: return null
    }
    return files.flatMapTo(HashSet()) { definedSymbols(it.readBytes()) }
  }

  private class Section(val type: Int, val offset: Long, val size: Long, val link: Int)

  private class Elf(data: ByteArray) {
    val buf: ByteBuffer = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val sections: List<Section>

    init {
      require(
        data.size >= 64 &&
          buf.getInt(0) == 0x464c457f &&
          data[4].toInt() == 2 &&
          data[5].toInt() == 1,
      ) {
        "not a 64-bit little-endian ELF"
      }
      val shoff = buf.getLong(0x28)
      val shentsize = buf.getShort(0x3A).toInt() and 0xffff
      val shnum = buf.getShort(0x3C).toInt() and 0xffff
      sections =
        (0 until shnum).map {
          val at = (shoff + it.toLong() * shentsize).toInt()
          Section(
            buf.getInt(at + 4),
            buf.getLong(at + 24),
            buf.getLong(at + 32),
            buf.getInt(at + 40),
          )
        }
    }

    fun section(type: Int): Section? = sections.firstOrNull { it.type == type }

    fun string(table: Section, offset: Int): String {
      val start = (table.offset + offset).toInt()
      var end = start
      while (buf.get(end).toInt() != 0) end++
      return String(buf.array(), start, end - start, Charsets.UTF_8)
    }
  }
}
