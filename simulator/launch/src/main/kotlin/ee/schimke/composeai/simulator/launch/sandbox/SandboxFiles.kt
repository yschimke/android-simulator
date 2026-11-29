package ee.schimke.composeai.simulator.launch.sandbox

import java.io.File
import java.io.IOException
import java.nio.file.AccessDeniedException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.NoSuchFileException
import java.nio.file.Path
import java.nio.file.SecureDirectoryStream
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributeView
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.PosixFilePermissions

/**
 * What the unsandboxed shell does with directories a sandboxed app can write, without letting the
 * app point it anywhere else. The app can put a symbolic link anywhere it may write, and a link is
 * resolved by whoever follows it: in the shell, outside the sandbox, it would reach the user's own
 * files. So the shell never follows one there:
 * - [deleteTree] deletes a link, not what it points to;
 * - [copyOut] reads an app's file through a reader running in the app's own sandbox, which sees
 *   only what the app sees;
 * - files going in are written to a directory the app can only read (the shell's inbox), never into
 *   one it can write.
 */
public object SandboxFiles {

  /**
   * Deletes [root] and everything under it, without following symbolic links, and through
   * directories the app made unreadable (`chmod 000`), which would otherwise be left on disk for
   * good. Each directory is opened relative to its parent and refused if it is a link, so one the
   * app swaps for a link mid-walk is never entered: a path-by-path walk would follow it and delete
   * files elsewhere.
   */
  public fun deleteTree(root: File) {
    val path = root.toPath()
    val attrs =
      try {
        Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
      } catch (_: NoSuchFileException) {
        return
      }
    if (!attrs.isDirectory) {
      Files.deleteIfExists(path)
      return
    }
    val stream =
      openDirectory { Files.newDirectoryStream(path) }
        ?: run {
          ownerOnly(path)
          Files.newDirectoryStream(path)
        }
    if (stream is SecureDirectoryStream<Path>) {
      stream.use { deleteIn(it, path) }
    } else {
      stream.close()
      walkDelete(path)
    }
    Files.deleteIfExists(path)
  }

  /** Empties the directory [dir] is open on (at [path]), entry by entry, relative to it. */
  private fun deleteIn(dir: SecureDirectoryStream<Path>, path: Path) {
    val names = dir.map { it.fileName }
    for (name in names) {
      val attrs =
        try {
          dir
            .getFileAttributeView(
              name,
              BasicFileAttributeView::class.java,
              LinkOption.NOFOLLOW_LINKS,
            )
            .readAttributes()
        } catch (_: NoSuchFileException) {
          continue
        }
      if (attrs.isDirectory) {
        val child =
          openDirectory { dir.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS) }
            ?: run {
              // Unreadable: made the owner's again by its path, since a no-follow chmod opens the
              // directory first, which is what it refuses. Its jail has exited by now, so nothing
              // swaps it for a link meanwhile, and the open below refuses a link anyway.
              ownerOnly(path.resolve(name))
              dir.newDirectoryStream(name, LinkOption.NOFOLLOW_LINKS)
            }
        child.use { deleteIn(it as SecureDirectoryStream<Path>, path.resolve(name)) }
        dir.deleteDirectory(name)
      } else {
        dir.deleteFile(name)
      }
    }
  }

  /** The directory [open] opens, or null when it may not be read (`chmod 000`). */
  private fun <T> openDirectory(open: () -> T): T? =
    try {
      open()
    } catch (_: AccessDeniedException) {
      null
    }

  /** Makes the directory at [path] the owner's to list and empty; never a link's target. */
  private fun ownerOnly(path: Path) {
    val attrs =
      Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
    if (attrs.isDirectory) Files.setPosixFilePermissions(path, OWNER_ONLY)
  }

  private val OWNER_ONLY = PosixFilePermissions.fromString("rwx------")

  /** Where there is no [SecureDirectoryStream]: a walk that deletes links rather than entering. */
  private fun walkDelete(path: Path) {
    Files.walkFileTree(
      path,
      object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
          if (!Files.isReadable(dir)) ownerOnly(dir)
          return FileVisitResult.CONTINUE
        }

        // A link, to a directory or not, is visited as a file: it is deleted, not entered.
        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          Files.deleteIfExists(file)
          return FileVisitResult.CONTINUE
        }

        override fun visitFileFailed(file: Path, exc: IOException): FileVisitResult {
          Files.deleteIfExists(file)
          return FileVisitResult.CONTINUE
        }

        override fun postVisitDirectory(dir: Path, exc: IOException?): FileVisitResult {
          if (dir != path) Files.deleteIfExists(dir)
          return FileVisitResult.CONTINUE
        }
      },
    )
  }

  /**
   * Copies [source], a file in a directory the sandboxed app can write ([readable]), to [target] on
   * the host: read by `cat` in a sandbox that sees only [readable], so a link the app made can
   * reach nothing the app could not. [target] is written whole or not at all.
   */
  public fun copyOut(sandbox: Sandbox, readable: Set<File>, source: File, target: File) {
    val command =
      sandbox.wrap(listOf("cat", "--", source.absolutePath), SandboxPolicy(read = readable))
    target.absoluteFile.parentFile?.mkdirs()
    val temp = File(target.absoluteFile.parentFile, ".${target.name}.part")
    val process = ProcessBuilder(command).redirectError(ProcessBuilder.Redirect.DISCARD).start()
    process.outputStream.close()
    process.inputStream.use { input -> temp.outputStream().use { input.copyTo(it) } }
    if (process.waitFor() != 0) {
      temp.delete()
      throw IOException("cannot read ${source.name} from the app's storage")
    }
    Files.move(
      temp.toPath(),
      target.toPath(),
      StandardCopyOption.REPLACE_EXISTING,
      StandardCopyOption.ATOMIC_MOVE,
    )
  }
}
