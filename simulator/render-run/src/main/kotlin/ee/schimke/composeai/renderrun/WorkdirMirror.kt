package ee.schimke.composeai.renderrun

import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

/**
 * One side of a session's work directory, kept in step with the other side's by files, not by a
 * shared file system.
 *
 * Each side calls [changes] at the points the protocol orders it to (the guest before relaying a
 * child's stdout, the host before relaying its stdin), sends what changed, and records it; the
 * other side [apply]s each file and records it, so nothing it receives is sent back. Only regular
 * files cross: a symbolic link, a device or a FIFO in the directory is skipped, never followed, so
 * a child cannot use the mirror to read outside its directory.
 */
internal class WorkdirMirror(
  val root: File,
  private val maxFileBytes: Long = DEFAULT_MAX_FILE_BYTES,
  private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
  private val maxFiles: Int = DEFAULT_MAX_FILES,
  /** Paths the other side may not replace or delete: the inputs this side staged. */
  private val protectedPaths: Set<String> = emptySet(),
) {
  private data class Stamp(val size: Long, val modified: Long, val key: Any?)

  private val known = HashMap<String, Stamp>()
  private var received = 0L

  /** Where incoming files are assembled before they move into place; never mirrored. */
  private val incoming = File(root, INCOMING_DIR)

  sealed interface Change {
    val rel: String

    data class Write(override val rel: String, val file: File) : Change

    data class Delete(override val rel: String) : Change
  }

  /** Records every file now under [root] as in step, so only later writes are [changes]. */
  @Synchronized
  fun baseline() {
    known.clear()
    walk { rel, attributes -> known[rel] = stamp(attributes) }
  }

  /** The files written or removed since they were last recorded, then records them. */
  @Synchronized
  fun changes(): List<Change> {
    val seen = HashSet<String>()
    val out = mutableListOf<Change>()
    val complete = walk { rel, attributes ->
      seen += rel
      val now = stamp(attributes)
      if (known[rel] != now) {
        if (attributes.size() <= maxFileBytes) out += Change.Write(rel, File(root, rel))
        known[rel] = now
      }
    }
    // A walk cut short at the file limit says nothing about the files it did not reach.
    if (complete)
      for (rel in known.keys.toList()) {
        if (rel !in seen) {
          known.remove(rel)
          out += Change.Delete(rel)
        }
      }
    return out
  }

  /** A temporary file to assemble an incoming [rel] in, on the same file system as [root]. */
  fun incomingFile(): File {
    incoming.mkdirs()
    return File.createTempFile("in-", ".part", incoming)
  }

  /**
   * Moves [assembled] into place as [rel] and records it. Refused (and [assembled] deleted) when
   * [rel] escapes [root], passes through a symbolic link, names a protected input, or would take
   * the session past its limits.
   */
  @Synchronized
  fun apply(rel: String, assembled: File, executable: Boolean = false): Boolean {
    val target = resolve(rel)
    if (target == null || rel in protectedPaths || !withinLimits(assembled.length())) {
      assembled.delete()
      return false
    }
    target.parentFile.mkdirs()
    if (!insideRoot(target.parentFile)) {
      assembled.delete()
      return false
    }
    Files.move(
      assembled.toPath(),
      target.toPath(),
      StandardCopyOption.REPLACE_EXISTING,
      StandardCopyOption.ATOMIC_MOVE,
    )
    if (executable) target.setExecutable(true, true)
    received += target.length()
    known[rel] =
      stamp(Files.readAttributes(target.toPath(), BasicFileAttributes::class.java, NOFOLLOW))
    return true
  }

  /** Removes [rel] (a file the other side removed) and records it. */
  @Synchronized
  fun delete(rel: String): Boolean {
    val target = resolve(rel) ?: return false
    if (rel in protectedPaths || !insideRoot(target.parentFile)) return false
    if (!Files.isRegularFile(target.toPath(), NOFOLLOW)) return false
    known.remove(rel)
    return target.delete()
  }

  private fun withinLimits(bytes: Long): Boolean =
    bytes <= maxFileBytes && received + bytes <= maxTotalBytes && known.size < maxFiles

  private fun resolve(rel: String): File? {
    val safe = RenderWire.safeRelative(rel) ?: return null
    if (safe == INCOMING_DIR || safe.startsWith("$INCOMING_DIR/")) return null
    // No symbolic link anywhere on the way, not only at the end: a link to a directory would
    // carry mkdirs and the move out of the root.
    var at = root
    for (segment in safe.split('/')) {
      at = File(at, segment)
      if (Files.isSymbolicLink(at.toPath())) return null
    }
    return at
  }

  /** Records [rel] as in step after another process wrote it (so it is not sent back). */
  @Synchronized
  fun record(rel: String) {
    val safe = RenderWire.safeRelative(rel) ?: return
    val attributes =
      runCatching {
        Files.readAttributes(File(root, safe).toPath(), BasicFileAttributes::class.java, NOFOLLOW)
      }
        .getOrNull() ?: return
    if (attributes.isRegularFile) known[safe] = stamp(attributes)
  }

  /** Forgets [rel] after another process removed it. */
  @Synchronized
  fun forget(rel: String) {
    known.remove(rel)
  }

  /** Whether [dir] really is under [root], with no symbolic link on the way. */
  private fun insideRoot(dir: File): Boolean =
    try {
      val real = dir.toPath().toRealPath()
      real.startsWith(root.toPath().toRealPath())
    } catch (_: IOException) {
      false
    }

  /** Visits every regular file; false when the walk stopped at [maxFiles]. */
  private fun walk(visit: (String, BasicFileAttributes) -> Unit): Boolean {
    if (!root.isDirectory) return true
    val base = root.toPath()
    var count = 0
    Files.walkFileTree(
      base,
      object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult =
          if (dir != base && base.relativize(dir).toString() == INCOMING_DIR) {
            FileVisitResult.SKIP_SUBTREE
          } else FileVisitResult.CONTINUE

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          if (!attrs.isRegularFile) return FileVisitResult.CONTINUE
          if (++count > maxFiles) return FileVisitResult.TERMINATE
          visit(base.relativize(file).joinToString("/"), attrs)
          return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult =
          FileVisitResult.CONTINUE
      },
    )
    return count <= maxFiles
  }

  private fun stamp(attributes: BasicFileAttributes): Stamp =
    Stamp(
      attributes.size(),
      attributes.lastModifiedTime().to(java.util.concurrent.TimeUnit.NANOSECONDS),
      attributes.fileKey(),
    )

  companion object {
    const val INCOMING_DIR: String = ".render-run-incoming"
    const val DEFAULT_MAX_FILE_BYTES: Long = 512L * 1024 * 1024
    const val DEFAULT_MAX_TOTAL_BYTES: Long = 8L * 1024 * 1024 * 1024
    const val DEFAULT_MAX_FILES: Int = 200_000
    private val NOFOLLOW = LinkOption.NOFOLLOW_LINKS

    /** Copies [source] to a fresh incoming file of [mirror], for [apply]. */
    fun copyIn(mirror: WorkdirMirror, source: File): File =
      mirror.incomingFile().also { part ->
        source.inputStream().use { input -> FileOutputStream(part).use { input.copyTo(it) } }
      }
  }
}
