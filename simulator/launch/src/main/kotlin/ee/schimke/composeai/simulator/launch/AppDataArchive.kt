package ee.schimke.composeai.simulator.launch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * An app's data as one zip: a `snapshotData` snapshot (`data/`, `external/`, permissions, the app's
 * settings) as the simulator's `exportData` answers it, and as a launch restores it from
 * (`composeai.simulator.restoreData`) once [unzip]ped. It is what moves when a session continues on
 * another machine: the web viewer to the desktop, or back.
 */
public object AppDataArchive {
  /** The most a handed-over app's data may be, zipped: the runner's frame is 16 MB, as base64. */
  public const val MAX_BYTES: Int = 10 * 1024 * 1024

  /** The file at the root of what apksim saved, which the simulator's data lacks. */
  public const val APKSIM_ABOUT: String = "apksim-data.json"

  private val CACHES = listOf("data/cache", "data/code_cache")

  /** The simulator's AndroidKeyStoreProvider.SNAPSHOT_FILE. */
  private const val SIMULATOR_KEYS = "keystore.json"

  /** Whose data an archive is: each engine lays it out in its own way. */
  public enum class Layout {
    APKSIM,
    SIMULATOR,

    /**
     * The simulator's, with keys of the app's in it: apksim cannot read those, nor then what they
     * encrypted.
     */
    SIMULATOR_WITH_KEYS,
  }

  /**
   * The [Layout] of the archive [bytes]. Of one that cannot be read, or that [unzip] would refuse
   * for its size, it is what was seen until then: the launch that unpacks it says what is wrong.
   */
  public fun layoutOf(bytes: ByteArray): Layout {
    var layout = Layout.SIMULATOR
    try {
      ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
        val buffer = ByteArray(64 * 1024)
        var total = 0L
        while (total <= MAX_BYTES * 8L) {
          val entry = zip.nextEntry ?: break
          if (entry.name == APKSIM_ABOUT) return Layout.APKSIM
          if (entry.name == SIMULATOR_KEYS && !isEmptyObject(zip.readNBytes(MAX_EMPTY))) {
            layout = Layout.SIMULATOR_WITH_KEYS
          }
          // Read here, not skipped by the next entry, which would inflate any amount.
          while (total <= MAX_BYTES * 8L) {
            val n = zip.read(buffer)
            if (n < 0) break
            total += n
          }
          if (total > MAX_BYTES * 8L) return layout
        }
      }
    } catch (_: IOException) {}
    return layout
  }

  private const val MAX_EMPTY = 64

  private fun isEmptyObject(start: ByteArray) =
    start.decodeToString().filterNot(Char::isWhitespace) == "{}"

  /**
   * [dir], an unpacked archive, as apksim starts [packageName] from it. The simulator's data loses
   * what apksim has no place for: its settings, permissions and keys.
   */
  public fun forApksim(dir: File, packageName: String) {
    val about = File(dir, APKSIM_ABOUT)
    if (about.isFile) return
    File(dir, "data").mkdirs()
    val external = File(dir, "external")
    if (external.isDirectory) {
      val sdcard = File(dir, "device/sdcard")
      sdcard.parentFile.mkdirs()
      if (!external.renameTo(sdcard)) throw IOException("could not move $external")
    }
    about.writeText(JsonObject(mapOf("package" to JsonPrimitive(packageName))).toString() + "\n")
  }

  /**
   * The regular files under [dir], zipped, with `/`-separated paths relative to it. Links are left
   * out: an app can point one at any file of whoever runs this. So are the app's caches, which
   * Android may empty at any time: there is little room.
   */
  public fun zip(dir: File): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      Files.walk(dir.toPath())
        .use { paths ->
          paths.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.toList()
        }
        .filterNot { file -> CACHES.any { file.startsWith(dir.toPath().resolve(it)) } }
        .map(Path::toFile)
        .sortedBy { it.path }
        .forEach { file ->
          zip.putNextEntry(ZipEntry(file.relativeTo(dir).invariantSeparatorsPath))
          file.inputStream().use { it.copyTo(zip) }
          zip.closeEntry()
          if (out.size() > MAX_BYTES)
            throw IOException("the app's data is over ${MAX_BYTES / 1024 / 1024} MB")
        }
    }
    return out.toByteArray()
  }

  /**
   * [bytes] into [dir], which must be new or empty. An entry that would land outside it (`..`, an
   * absolute path) is refused, as is more than [MAX_BYTES] × 8 unpacked.
   */
  public fun unzip(bytes: ByteArray, dir: File) {
    require(!dir.exists() || dir.list().isNullOrEmpty()) { "$dir is not new or empty" }
    dir.mkdirs()
    val root = dir.canonicalFile
    var total = 0L
    ZipInputStream(ByteArrayInputStream(bytes)).use { zip ->
      while (true) {
        val entry = zip.nextEntry ?: break
        val target = File(root, entry.name).canonicalFile
        if (!target.path.startsWith(root.path + File.separator)) {
          throw IOException("a data archive entry outside its directory: ${entry.name}")
        }
        if (entry.isDirectory) {
          target.mkdirs()
          continue
        }
        target.parentFile.mkdirs()
        target.outputStream().use { out ->
          val buffer = ByteArray(64 * 1024)
          while (true) {
            val n = zip.read(buffer)
            if (n < 0) break
            total += n
            if (total > MAX_BYTES * 8L) throw IOException("a data archive unpacks too large")
            out.write(buffer, 0, n)
          }
        }
      }
    }
  }
}
