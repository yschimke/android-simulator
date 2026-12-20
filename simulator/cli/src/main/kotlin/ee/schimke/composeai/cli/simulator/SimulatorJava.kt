package ee.schimke.composeai.cli.simulator

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets

/**
 * The JDK `compose-preview android-simulator` runs the simulator on. Robolectric's simulator needs
 * 21 or newer (its `ShadowUiAutomation` calls `List.getFirst()`), while the CLI itself runs on 17,
 * so the launch cannot simply reuse its own JVM.
 *
 * In order: `--java` (a `java` binary or a JDK home), `COMPOSE_PREVIEW_SIMULATOR_JAVA`, the CLI's
 * own JVM, `JAVA_HOME`, then standard Linux system JDKs (`/usr/lib/jvm`) — the first that is new
 * enough. Unless `--java` is explicitly given, GRTE-linked JDKs (for example
 * `/usr/local/buildtools/java/...` or binaries whose ELF interpreter references `/usr/grte/`) are
 * deprioritized in favor of a standard system JDK, because GRTE's older glibc cannot load
 * `libbionicloader.so`; a qualifying GRTE JDK is still used as a last resort when no standard JDK
 * is installed.
 */
internal object SimulatorJava {

  const val MIN_FEATURE = 21
  const val ENV = "COMPOSE_PREVIEW_SIMULATOR_JAVA"

  private const val ELF_PT_INTERP = 3

  /** A `java` binary and its feature version. */
  data class Java(val binary: File, val feature: Int)

  /** The chosen JDK, or the reason none qualifies (every candidate looked at, and why). */
  sealed interface Result {
    data class Found(val java: Java) : Result

    data class NotFound(val tried: List<String>) : Result
  }

  fun resolve(
    explicit: String?,
    env: (String) -> String? = System::getenv,
    ownHome: String? = System.getProperty("java.home"),
    systemJdks: List<File> = defaultSystemJdks(),
    isGrte: (File) -> Boolean = ::isGrteJdk,
  ): Result {
    val candidates = buildList {
      explicit?.let { add("--java" to it) }
      env(ENV)?.takeIf { it.isNotBlank() }?.let { add(ENV to it) }
      ownHome?.let { add("this JVM" to it) }
      env("JAVA_HOME")?.takeIf { it.isNotBlank() }?.let { add("JAVA_HOME" to it) }
      for (jdk in systemJdks) {
        add("system JDK" to jdk.path)
      }
    }
    val tried = mutableListOf<String>()
    var grteFallback: Java? = null
    for ((source, path) in candidates) {
      val home = jdkHome(File(path))
      val binary = home?.let { javaBinary(it) }
      val feature = home?.let { featureVersion(it) }
      when {
        home == null || binary == null -> tried += "$source ($path): not a JDK"
        feature == null -> tried += "$source ($path): no readable `release` file"
        feature < MIN_FEATURE -> tried += "$source ($path): Java $feature"
        source != "--java" && isGrte(binary) -> {
          tried += "$source ($path): Java $feature (GRTE-linked)"
          if (grteFallback == null) grteFallback = Java(binary, feature)
        }
        else -> return Result.Found(Java(binary, feature))
      }
      // An explicit choice that does not qualify is an error, not a cue to look elsewhere.
      if (source == "--java") return Result.NotFound(tried)
    }
    if (grteFallback != null) return Result.Found(grteFallback)
    return Result.NotFound(tried)
  }

  /** Standard system JDK homes on Linux (`/usr/lib/jvm`), preferring OpenJDK 24+, then 21+. */
  internal fun defaultSystemJdks(jvmRoot: File = File("/usr/lib/jvm")): List<File> {
    if (!jvmRoot.isDirectory) return emptyList()
    val preferredNames =
      listOf(
        "java-25-openjdk-amd64",
        "java-25-openjdk-arm64",
        "java-25-openjdk",
        "java-24-openjdk-amd64",
        "java-24-openjdk-arm64",
        "java-24-openjdk",
        "java-21-openjdk-amd64",
        "java-21-openjdk-arm64",
        "java-21-openjdk",
        "default-java",
      )
    val seen = LinkedHashSet<String>()
    val result = mutableListOf<File>()
    fun addIfNew(dir: File) {
      if (!dir.isDirectory) return
      val key = runCatching { dir.canonicalPath }.getOrElse { dir.absolutePath }
      if (seen.add(key)) result += dir
    }
    for (name in preferredNames) {
      addIfNew(File(jvmRoot, name))
    }
    jvmRoot.listFiles { f -> f.isDirectory }.orEmpty().sortedBy { it.name }.forEach(::addIfNew)
    return result
  }

  /**
   * Whether [binary] belongs to a Google GRTE-linked JDK (either by path under
   * `/usr/local/buildtools/java/` or `/usr/grte/`, or by an ELF `PT_INTERP` header pointing into
   * `/usr/grte/`).
   */
  internal fun isGrteJdk(binary: File): Boolean {
    val paths =
      listOfNotNull(
        binary.path,
        runCatching { binary.canonicalPath }.getOrNull(),
      )
    if (paths.any { it.contains("/usr/local/buildtools/java/") || it.contains("/usr/grte/") }) {
      return true
    }
    val interp = elfInterpreter(binary) ?: return false
    return interp.contains("/usr/grte/")
  }

  /** Reads the ELF `PT_INTERP` dynamic linker path from [file], or null if not a dynamic ELF. */
  internal fun elfInterpreter(file: File): String? {
    if (!file.isFile) return null
    return try {
      RandomAccessFile(file, "r").use { raf ->
        if (raf.length() < 64) return null
        val ident = ByteArray(16)
        raf.readFully(ident)
        if (
          ident[0] != 0x7f.toByte() ||
            ident[1] != 'E'.code.toByte() ||
            ident[2] != 'L'.code.toByte() ||
            ident[3] != 'F'.code.toByte()
        ) {
          return null
        }
        val elfClass = ident[4].toInt() and 0xff
        val elfData = ident[5].toInt() and 0xff
        val order =
          when (elfData) {
            1 -> ByteOrder.LITTLE_ENDIAN
            2 -> ByteOrder.BIG_ENDIAN
            else -> return null
          }
        val header = ByteArray(64)
        raf.seek(0)
        raf.readFully(header)
        val buf = ByteBuffer.wrap(header).order(order)
        val phoff: Long
        val phentsize: Int
        val phnum: Int
        when (elfClass) {
          1 -> { // ELF32
            phoff = buf.getInt(28).toLong() and 0xffffffffL
            phentsize = buf.getShort(42).toInt() and 0xffff
            phnum = buf.getShort(44).toInt() and 0xffff
          }
          2 -> { // ELF64
            phoff = buf.getLong(32)
            phentsize = buf.getShort(54).toInt() and 0xffff
            phnum = buf.getShort(56).toInt() and 0xffff
          }
          else -> return null
        }
        if (phoff <= 0 || phentsize < 32 || phnum <= 0) return null
        val entry = ByteArray(phentsize)
        for (i in 0 until phnum) {
          val offset = phoff + i.toLong() * phentsize
          if (offset + phentsize > raf.length()) break
          raf.seek(offset)
          raf.readFully(entry)
          val pbuf = ByteBuffer.wrap(entry).order(order)
          val pType = pbuf.getInt(0)
          if (pType != ELF_PT_INTERP) continue
          val pOffset: Long
          val pFilesz: Long
          if (elfClass == 1) {
            pOffset = pbuf.getInt(4).toLong() and 0xffffffffL
            pFilesz = pbuf.getInt(16).toLong() and 0xffffffffL
          } else {
            pOffset = pbuf.getLong(8)
            pFilesz = pbuf.getLong(32)
          }
          if (pOffset < 0 || pFilesz <= 0 || pFilesz > 4096 || pOffset + pFilesz > raf.length()) {
            return null
          }
          val bytes = ByteArray(pFilesz.toInt())
          raf.seek(pOffset)
          raf.readFully(bytes)
          val end = bytes.indexOf(0.toByte()).let { if (it < 0) bytes.size else it }
          return String(bytes, 0, end, StandardCharsets.UTF_8)
        }
        null
      }
    } catch (_: Exception) {
      null
    }
  }

  /** [path] as a JDK home: itself, or the home above a `bin/java` binary. */
  internal fun jdkHome(path: File): File? {
    if (File(path, "release").isFile || File(path, "bin").isDirectory) return path
    val parent = path.absoluteFile.parentFile ?: return null
    if (path.isFile && parent.name == "bin") return parent.parentFile
    return null
  }

  private fun javaBinary(home: File): File? =
    listOf(File(home, "bin/java"), File(home, "bin/java.exe")).firstOrNull { it.isFile }

  /** `JAVA_VERSION` from a JDK's `release` file: `"21.0.2"` is 21, `"1.8.0_402"` is 8. */
  internal fun featureVersion(home: File): Int? {
    val release = File(home, "release").takeIf { it.isFile } ?: return null
    val version =
      release
        .readLines()
        .firstOrNull { it.startsWith("JAVA_VERSION=") }
        ?.substringAfter('=')
        ?.trim()
        ?.trim('"') ?: return null
    return parseFeature(version)
  }

  internal fun parseFeature(version: String): Int? {
    val parts = version.split('.', '_', '-', '+')
    val first = parts.firstOrNull()?.toIntOrNull() ?: return null
    return if (first == 1) parts.getOrNull(1)?.toIntOrNull() else first
  }
}
