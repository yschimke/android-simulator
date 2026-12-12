package ee.schimke.composeai.simulator.launch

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
 * (`docs/design/SIMULATOR_BIONIC.md`), on a Linux x86_64 host. [standInsFor] decides whether an APK
 * takes it: a React Native APK does, against the stand-ins (`libc.so` and the platform libraries)
 * the distribution ships in `lib-bionic/`; [ENV] names another directory of them
 * (`host-natives/bionic/build.sh <dir>`) for any APK, or turns the route off.
 *
 * [prepare] copies the stand-ins and the APK's `lib/x86_64/` libraries into a directory cached by
 * both, unpacking Android packed relocations ([unpackRelocations]) and rewriting each library's
 * symbol versions ([rewrite]) so that what the stand-in `libc.so` defines binds to it and the rest
 * to glibc. The simulator gets the directory as its `java.library.path` and as [PROPERTY], which
 * has `SoLoaderHost` load every library in it `RTLD_DEEPBIND` and in dependency order.
 */
public object BionicLibraries {
  /**
   * A directory of stand-ins (`host-natives/bionic/build.sh <dir>`), used for any APK with x86_64
   * libraries; or `off`, for none.
   */
  public const val ENV: String = "ANDROID_SIMULATOR_BIONIC"

  /** The distribution's stand-ins, built by `:simulator-cli:stageBionic`. */
  public const val SIDECAR: String = "lib-bionic"

  /** A library only a React Native APK carries: those take the route by default. */
  private const val REACT_NATIVE = "libreactnative.so"

  /** `SoLoaderHost.BIONIC_DIR`. */
  public const val PROPERTY: String = "composeai.simulator.bionic.dir"

  /**
   * JNA's search path. JNA does not read `java.library.path`, so a library an app opens through JNA
   * (a UniFFI binding's: Element X's `libmatrix_sdk_ffi.so`) is found in the readied directory only
   * through this, as for its host builds (`SIMULATOR_NATIVE_LIBRARIES.md`). `SoLoaderHost` has
   * already loaded it from there, so JNA's `dlopen` gets that copy.
   */
  public const val JNA_LIBRARY_PATH: String = "jna.library.path"

  /** The system properties a simulator takes for [dir], a directory [prepare] readied. */
  public fun properties(dir: File): Map<String, String> =
    mapOf(PROPERTY to dir.absolutePath, JNA_LIBRARY_PATH to dir.absolutePath)

  /** Bumped when [rewrite] changes what it writes, so cached directories are rebuilt. */
  internal const val STAMP = "bionic-4"

  private const val ABI_DIR = "lib/x86_64/"
  private const val SHT_DYNSYM = 11
  private const val SHT_GNU_VERNEED = 0x6FFFFFFE
  private const val SHT_GNU_VERSYM = 0x6FFFFFFF
  private const val VER_FLG_WEAK = 0x2
  private const val VER_NDX_GLOBAL = 1
  private const val PT_LOAD = 1
  private const val PT_DYNAMIC = 2
  private const val PT_NOTE = 4
  private const val PF_R = 4
  private const val DT_RELA = 7L
  private const val DT_RELASZ = 8L
  private const val DT_RELAENT = 9L
  private const val DT_INIT_ARRAY = 25L
  private const val DT_FINI_ARRAY = 26L
  private const val DT_INIT_ARRAYSZ = 27L
  private const val DT_FINI_ARRAYSZ = 28L
  private const val DT_ANDROID_RELA = 0x60000011L
  private const val DT_ANDROID_RELASZ = 0x60000012L
  // libstdc++.so: bionic's is operator new/delete and the C++ static-initialization guards
  // (__cxa_guard_*, at LIBC_O), which the shim defines; the rest bind to the host's.
  private val BIONIC = setOf("libc.so", "libm.so", "libdl.so", "libstdc++.so")

  /**
   * The host libraries an import that the shim does not define must be found in: glibc, and
   * libgcc_s for the unwinder (`_Unwind_Resume`), which bionic's libc exports and the stand-in
   * libc.so links so that it is loaded whatever the JVM is linked against.
   */
  private val GLIBC = listOf("libc.so.6", "libm.so.6", "libgcc_s.so.1")
  private val GLIBC_DIRS =
    listOf("/lib/x86_64-linux-gnu", "/usr/lib/x86_64-linux-gnu", "/lib64", "/usr/lib64")

  /**
   * The stand-ins [apk] is readied against, or null when it does not take this route: [ENV]'s
   * directory for any APK, else the distribution's ([bundled]) for a React Native APK on Linux
   * x86_64 (other hosts fall back to host builds without a word).
   */
  public fun standInsFor(
    apk: File,
    env: (String) -> String? = System::getenv,
    /** The distribution's [SIDECAR] directory, when it has one. */
    bundled: () -> File?,
    platform: String? = HostNatives.currentPlatformToken(),
  ): File? {
    val setting = env(ENV)?.trim().orEmpty()
    if (setting.lowercase() in setOf("off", "0", "false")) return null
    if (setting.isNotEmpty()) return File(setting)
    if (platform != "linux-x86_64") return null
    val reactNative = runCatching {
      ZipFile(apk).use { it.getEntry(ABI_DIR + REACT_NATIVE) != null }
    }
      .getOrDefault(false)
    return if (reactNative) bundled() else null
  }

  /**
   * The distribution's stand-ins for the libraries of [apk] that no host build stands in for, on
   * Linux x86_64: an app's own C or C++ (Freebloks' `libktx`, Antimine's `libsgtatham`) loads as
   * its Android build. Null when [ENV] is `off` or names a directory ([standInsFor] then decides
   * for every library), or on any other host.
   */
  public fun standInsForRest(
    env: (String) -> String? = System::getenv,
    /** The distribution's [SIDECAR] directory, when it has one. */
    bundled: () -> File?,
    platform: String? = HostNatives.currentPlatformToken(),
  ): File? {
    if (env(ENV)?.trim().orEmpty().isNotEmpty()) return null
    if (platform != "linux-x86_64") return null
    return bundled()
  }

  /**
   * The readied directory for [apk], or null (logged) when this host or APK cannot take the route:
   * not Linux x86_64, no x86_64 libraries in the APK, or the stand-ins missing.
   */
  public fun prepare(
    apk: File,
    standIns: File,
    cacheRoot: File,
    log: (String) -> Unit = { System.err.println(it) },
    platform: String? = HostNatives.currentPlatformToken(),
    /** File names (`libgdx.so`) left out: those a host build stands in for. */
    skip: Set<String> = emptySet(),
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
          .filter { it.name.removePrefix(ABI_DIR) !in skip }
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
          val name = entry.name.removePrefix(ABI_DIR)
          val packed = zip.getInputStream(entry).use { it.readBytes() }
          val data =
            try {
              unpackRelocations(packed) ?: packed
            } catch (e: IllegalStateException) {
              log("bionic: $name: ${e.message}; it loads with its relocations unapplied")
              packed
            }
          dropNullConstructors(data)
          val result = rewrite(data, keep)
          if (glibc != null) missing += result.cleared.filter { it !in glibc }
          File(work, name).writeBytes(data)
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
  public data class Rewrite(val cleared: List<String>, val kept: List<String>)

  /**
   * Edits [data], an x86_64 bionic library, in place (`.gnu.version` and `.gnu.version_r` only):
   * - an import from libc.so, libm.so, libdl.so or libstdc++.so that [shim] does not define has its
   *   version cleared, so it binds to glibc's own definition;
   * - one the shim defines is pointed at the library's `LIBC` need on libc.so, the version the
   *   shim's definitions carry;
   * - every version need on those four is made weak, so one the shim does not define (`LIBC_N`) is
   *   no error.
   */
  public fun rewrite(data: ByteArray, shim: Set<String>): Rewrite {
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

  /**
   * [data] with its Android packed relocations (`DT_ANDROID_RELA`, "APS2", which glibc's linker
   * ignores) written out as a plain `DT_RELA` table, or null when it has none. The table is
   * appended to the file in a new read-only `PT_LOAD`, made from the library's `PT_NOTE` header
   * (which only carries build notes), and the two Android tags become `DT_RELA` and `DT_RELASZ`.
   */
  internal fun unpackRelocations(data: ByteArray): ByteArray? {
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val phoff = buf.getLong(0x20).toInt()
    val phentsize = buf.getShort(0x36).toInt() and 0xffff
    val headers = (0 until (buf.getShort(0x38).toInt() and 0xffff)).map { phoff + it * phentsize }
    val loads = headers.filter { buf.getInt(it) == PT_LOAD }
    fun fileOffset(vaddr: Long): Int {
      val load =
        loads.firstOrNull {
          vaddr >= buf.getLong(it + 16) && vaddr < buf.getLong(it + 16) + buf.getLong(it + 32)
        } ?: error("packed relocations at ${vaddr.toString(16)} are outside the file")
      return (buf.getLong(load + 8) + vaddr - buf.getLong(load + 16)).toInt()
    }
    val dynamic = headers.firstOrNull { buf.getInt(it) == PT_DYNAMIC } ?: return null
    val tags = HashMap<Long, Int>() // tag -> its entry's file offset
    var at = buf.getLong(dynamic + 8).toInt()
    while (buf.getLong(at) != 0L) {
      tags.putIfAbsent(buf.getLong(at), at)
      at += 16
    }
    val packed = tags[DT_ANDROID_RELA] ?: return null
    val packedSize = tags[DT_ANDROID_RELASZ] ?: error("DT_ANDROID_RELA without its size")
    if (DT_RELA in tags) error("both DT_RELA and DT_ANDROID_RELA")
    if (DT_RELAENT !in tags) error("no DT_RELAENT")
    // glibc sizes the mapping from the last PT_LOAD in the header table, so the new one, which maps
    // past every other, must come after them.
    val note =
      headers.lastOrNull { buf.getInt(it) == PT_NOTE }?.takeIf { it > loads.last() }
        ?: error("no PT_NOTE after the PT_LOADs to carry the relocations")

    var p = fileOffset(buf.getLong(packed + 8))
    val end = p + buf.getLong(packedSize + 8).toInt()
    if (String(data, p, 4, Charsets.US_ASCII) != "APS2") error("packed relocations are not APS2")
    p += 4
    fun sleb(): Long {
      var result = 0L
      var shift = 0
      var b: Int
      do {
        check(p < end) { "packed relocations end early" }
        b = data[p++].toInt() and 0xff
        result = result or ((b and 0x7f).toLong() shl shift)
        shift += 7
      } while (b and 0x80 != 0)
      if (shift < 64 && b and 0x40 != 0) result = result or (-1L shl shift)
      return result
    }
    val count = sleb().toInt()
    var offset = sleb()
    var info = 0L
    var addend = 0L
    val table = ByteBuffer.allocate(count * 24).order(ByteOrder.LITTLE_ENDIAN)
    while (table.hasRemaining()) {
      val size = sleb().toInt()
      val flags = sleb().toInt()
      val byOffsetDelta = flags and 2 != 0
      val byInfo = flags and 1 != 0
      val byAddend = flags and 4 != 0
      val hasAddend = flags and 8 != 0
      val delta = if (byOffsetDelta) sleb() else 0L
      if (byInfo) info = sleb()
      if (hasAddend && byAddend) addend += sleb() else if (!hasAddend) addend = 0
      check(size > 0 && size * 24 <= table.remaining()) { "a packed relocation group overruns" }
      repeat(size) {
        offset += if (byOffsetDelta) delta else sleb()
        if (!byInfo) info = sleb()
        if (hasAddend && !byAddend) addend += sleb()
        table.putLong(offset).putLong(info).putLong(addend)
      }
    }

    val align = 0x4000L
    fun alignUp(v: Long) = (v + align - 1) / align * align
    val tableOffset = alignUp(data.size.toLong())
    val tableAddress = alignUp(loads.maxOf { buf.getLong(it + 16) + buf.getLong(it + 40) })
    val out = data.copyOf((tableOffset + table.capacity()).toInt())
    System.arraycopy(table.array(), 0, out, tableOffset.toInt(), table.capacity())
    ByteBuffer.wrap(out).order(ByteOrder.LITTLE_ENDIAN).apply {
      putInt(note, PT_LOAD).putInt(note + 4, PF_R)
      putLong(note + 8, tableOffset)
        .putLong(note + 16, tableAddress)
        .putLong(note + 24, tableAddress)
      putLong(note + 32, table.capacity().toLong()).putLong(note + 40, table.capacity().toLong())
      putLong(note + 48, align)
      putLong(packed, DT_RELA).putLong(packed + 8, tableAddress)
      putLong(packedSize, DT_RELASZ).putLong(packedSize + 8, table.capacity().toLong())
    }
    return out
  }

  /**
   * Shortens [data]'s `DT_INIT_ARRAY` past its trailing entries that are 0 or -1 and that no
   * `DT_RELA` relocation fills, and empties its `DT_FINI_ARRAY`, in place, and returns whether it
   * changed either. Bionic's linker skips such entries; glibc's calls them, and jumped to address 0
   * in the constructors of libraries older NDKs built (Status' `libucrop.so` ends both arrays with
   * a 0). Runs after [unpackRelocations], whose table the relocated entries are then in.
   *
   * Bionic runs a library's destructors only when it is unloaded, and an app's libraries never are:
   * its process is killed, not exited. glibc runs every loaded library's at the JVM's exit, on its
   * VM thread, which these libraries never expect (ZigZag's `libnms.so` lists a function that takes
   * a `JavaVM*` among them, and jumped into its own data when glibc called it). The stand-in
   * `__cxa_atexit` drops the destructors registered at run time for the same reason.
   */
  internal fun dropNullConstructors(data: ByteArray): Boolean {
    val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
    val phoff = buf.getLong(0x20).toInt()
    val phentsize = buf.getShort(0x36).toInt() and 0xffff
    val headers = (0 until (buf.getShort(0x38).toInt() and 0xffff)).map { phoff + it * phentsize }
    val loads = headers.filter { buf.getInt(it) == PT_LOAD }
    fun fileOffset(vaddr: Long): Int? {
      val load =
        loads.firstOrNull {
          vaddr >= buf.getLong(it + 16) && vaddr < buf.getLong(it + 16) + buf.getLong(it + 32)
        } ?: return null
      return (buf.getLong(load + 8) + vaddr - buf.getLong(load + 16)).toInt()
    }
    val dynamic = headers.firstOrNull { buf.getInt(it) == PT_DYNAMIC } ?: return false
    val tags = HashMap<Long, Int>() // tag -> its entry's file offset
    var at = buf.getLong(dynamic + 8).toInt()
    while (buf.getLong(at) != 0L) {
      tags.putIfAbsent(buf.getLong(at), at)
      at += 16
    }
    val relocated = HashSet<Long>()
    val rela = tags[DT_RELA]
    val relaSize = tags[DT_RELASZ]
    if (rela != null && relaSize != null) {
      val table = fileOffset(buf.getLong(rela + 8)) ?: return false
      val count = buf.getLong(relaSize + 8) / 24
      for (i in 0 until count) relocated += buf.getLong(table + (i * 24).toInt())
    }
    var changed = false
    for ((array, size) in
      listOf(DT_INIT_ARRAY to DT_INIT_ARRAYSZ, DT_FINI_ARRAY to DT_FINI_ARRAYSZ)) {
      val arrayTag = tags[array] ?: continue
      val sizeTag = tags[size] ?: continue
      val address = buf.getLong(arrayTag + 8)
      val start = fileOffset(address) ?: continue
      var bytes = if (array == DT_FINI_ARRAY) 0L else buf.getLong(sizeTag + 8)
      while (bytes >= 8) {
        val entry = address + bytes - 8
        val value = buf.getLong(start + (bytes - 8).toInt())
        if ((value != 0L && value != -1L) || entry in relocated) break
        bytes -= 8
      }
      if (bytes != buf.getLong(sizeTag + 8)) {
        buf.putLong(sizeTag + 8, bytes)
        changed = true
      }
    }
    return changed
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
