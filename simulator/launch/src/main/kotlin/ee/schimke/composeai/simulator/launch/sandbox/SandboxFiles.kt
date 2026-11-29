package ee.schimke.composeai.simulator.launch.sandbox

import java.io.File
import java.io.IOException
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes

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

  /** Deletes [root] and everything under it, without following symbolic links. */
  public fun deleteTree(root: File) {
    val path = root.toPath()
    if (!Files.exists(path, java.nio.file.LinkOption.NOFOLLOW_LINKS)) return
    Files.walkFileTree(
      path,
      object : SimpleFileVisitor<Path>() {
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
          Files.deleteIfExists(dir)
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
