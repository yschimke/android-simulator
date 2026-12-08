package ee.schimke.composeai.simulator.launch

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption

/**
 * Puts the host's files into a pooled jail's slot ([AppSimulatorSandbox.Jail.slot]), a directory
 * the jail may only read: a hard link where the slot is on the file's file system, so a classes jar
 * of hundreds of megabytes costs nothing, and a copy where it is not.
 */
internal object SlotFiles {

  /**
   * [source] at [target], linked or copied; [target]. A symbolic link is resolved first: a hard
   * link to the link itself would dangle in the slot, or point outside what the jail may read.
   */
  fun link(source: File, target: File): File {
    target.parentFile?.mkdirs()
    val real = source.toPath().toRealPath()
    try {
      Files.createLink(target.toPath(), real)
    } catch (_: IOException) {
      Files.copy(real, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    } catch (_: UnsupportedOperationException) {
      Files.copy(real, target.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
    return target
  }

  /**
   * [source]'s directories and regular files at [target], each file linked or copied; [target].
   * Symbolic links are left out, never followed: nothing outside [source] goes in.
   */
  fun linkTree(source: File, target: File): File {
    val root = source.toPath()
    Files.walk(root).use { paths ->
      for (path in paths) {
        val to = target.toPath().resolve(root.relativize(path).toString())
        when {
          Files.isSymbolicLink(path) -> Unit
          Files.isDirectory(path, LinkOption.NOFOLLOW_LINKS) -> Files.createDirectories(to)
          Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS) -> link(path.toFile(), to.toFile())
        }
      }
    }
    return target
  }
}
