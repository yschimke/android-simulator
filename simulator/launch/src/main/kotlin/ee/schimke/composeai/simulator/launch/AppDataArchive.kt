package ee.schimke.composeai.simulator.launch

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * An app's data as one zip: a `snapshotData` snapshot (`data/`, `external/`, permissions, the app's
 * settings) as the simulator's `exportData` answers it, and as a launch restores it from
 * (`composeai.simulator.restoreData`) once [unzip]ped. It is what moves when a session continues on
 * another machine: the web viewer to the desktop, or back.
 */
public object AppDataArchive {
  /** The most a handed-over app's data may be, zipped: the runner's frame is 16 MB, as base64. */
  public const val MAX_BYTES: Int = 10 * 1024 * 1024

  /** The regular files under [dir], zipped, with `/`-separated paths relative to it. */
  public fun zip(dir: File): ByteArray {
    val out = ByteArrayOutputStream()
    ZipOutputStream(out).use { zip ->
      dir
        .walkTopDown()
        .filter { it.isFile }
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
