package ee.schimke.composeai.renderrun

import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * The guest's store of the bytes a host sent it, each kept under the SHA-256 it was sent as and
 * only once its bytes hash to that name. Nothing a session reads comes from anywhere else: a host
 * that sends one file under another's name gets an error, not a substitution.
 *
 * Bounded by [maxBytes]: past it, the least recently used entries no session holds are dropped.
 */
internal class ContentStore(
  private val root: File,
  private val maxBytes: Long,
  private val maxEntryBytes: Long,
) {
  init {
    root.mkdirs()
    // Partial uploads of a previous life are never completed.
    root.listFiles { f -> f.name.startsWith(".") }?.forEach { it.delete() }
  }

  fun file(sha: String): File = File(root, RenderWire.requireSha(sha))

  fun has(sha: String): Boolean = file(sha).isFile.also { if (it) touch(sha) }

  private fun touch(sha: String) {
    runCatching { file(sha).setLastModified(System.currentTimeMillis()) }
  }

  /** One upload, written in order to a part file and verified against its name on [finish]. */
  inner class Upload(private val sha: String) {
    private val part = File(root, ".$sha.part-${System.nanoTime()}")
    private val out = FileOutputStream(part)
    private var written = 0L

    fun write(bytes: ByteArray) {
      require(written + bytes.size <= maxEntryBytes) {
        "a single input is at most $maxEntryBytes bytes"
      }
      out.write(bytes)
      written += bytes.size
    }

    /** Keeps the bytes as [sha], or throws (and keeps nothing) when they hash to anything else. */
    fun finish() {
      out.close()
      val actual = RenderWire.sha256(part)
      if (actual != sha) {
        part.delete()
        throw IllegalArgumentException("the bytes sent as $sha hash to $actual")
      }
      part.setReadOnly()
      Files.move(part.toPath(), file(sha).toPath(), StandardCopyOption.REPLACE_EXISTING)
      evict()
    }

    fun abandon() {
      runCatching { out.close() }
      part.delete()
    }
  }

  /** Drops least recently used entries until the store is under [maxBytes]. */
  @Synchronized
  fun evict(keep: Set<String> = emptySet()) {
    val entries = root.listFiles { f -> !f.name.startsWith(".") }?.toMutableList() ?: return
    var total = entries.sumOf { it.length() }
    if (total <= maxBytes) return
    entries.sortBy { it.lastModified() }
    for (entry in entries) {
      if (total <= maxBytes) break
      if (entry.name in keep) continue
      total -= entry.length()
      // A session that already linked or bound it keeps its copy: unlinking does not touch it.
      entry.delete()
    }
  }
}
