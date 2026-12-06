package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import java.io.File
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption

/**
 * Where a desktop app's data lives between launches: [dir]`/data`, a snapshot of the app's data
 * directory and external storage in the layout `snapshotData` writes and `restoreData` reads
 * (`:simulator-core`'s `AppFiles`). The simulator starts from it and the shell saves over it.
 *
 * A save never leaves a half-written snapshot in place: the simulator writes into `data.new`, which
 * then replaces `data` by rename, so a crash mid-save keeps the previous one.
 */
internal class DesktopProfile(val dir: File) {

  /** The snapshot a launch restores from, when there is one. */
  val snapshot: File
    get() = File(dir, "data")

  fun hasSnapshot(): Boolean {
    recover()
    return snapshot.isDirectory
  }

  /** A fresh, empty directory for the next save; `snapshotData` refuses anything else. */
  fun prepareSave(): File {
    recover()
    dir.mkdirs()
    val next = File(dir, "data.new")
    SandboxFiles.deleteTree(next)
    return next
  }

  /** Puts [saved], a finished `snapshotData`, in place of the current snapshot. */
  fun commit(saved: File) {
    val old = File(dir, "data.old")
    SandboxFiles.deleteTree(old)
    if (snapshot.exists()) move(snapshot, old)
    move(saved, snapshot)
    SandboxFiles.deleteTree(old)
  }

  /**
   * A save the process did not live to finish leaves `data.old` and no `data` when it stopped
   * between [commit]'s two moves: the previous snapshot, whole, goes back in place. (`data.new` may
   * be half-written, so it is never taken; the next save replaces it.)
   */
  private fun recover() {
    val old = File(dir, "data.old")
    if (!snapshot.exists() && old.isDirectory) move(old, snapshot)
  }

  /**
   * The app's data as another machine had it (a web session's `exportData`, handed over), in place
   * of this one's. The data it replaces is kept as `data.before-handoff`, the last such only.
   */
  fun restoreFrom(zip: ByteArray) {
    recover()
    if (snapshot.isDirectory) {
      val before = File(dir, "data.before-handoff")
      SandboxFiles.deleteTree(before)
      snapshot.copyRecursively(before)
    }
    val next = prepareSave()
    try {
      ee.schimke.composeai.simulator.launch.AppDataArchive.unzip(zip, next)
    } catch (e: Exception) {
      abandon(next)
      throw e
    }
    commit(next)
  }

  /**
   * The screen and display settings to resume at the next launch (`activity`, `savedState`,
   * `night`, `fontScale`): applied once the app is up, then deleted.
   */
  val resumeFile: File
    get() = File(dir, "resume.json")

  /**
   * Where the app came from (`server`, `appId`, `device`, `mode`, `version`): a simulator server's
   * app, run here, which its window can continue in the browser.
   */
  val originFile: File
    get() = File(dir, "origin.json")

  /** A save that failed: drop what it wrote. */
  fun abandon(saved: File) {
    SandboxFiles.deleteTree(saved)
  }

  private fun move(from: File, to: File) {
    try {
      Files.move(from.toPath(), to.toPath(), StandardCopyOption.ATOMIC_MOVE)
    } catch (_: AtomicMoveNotSupportedException) {
      Files.move(from.toPath(), to.toPath())
    }
  }

  companion object {
    /**
     * The default profile of [packageName]: under the platform's per-user data directory,
     * `$XDG_DATA_HOME` (`~/.local/share`) on Linux, `~/Library/Application Support` on macOS,
     * `%APPDATA%` on Windows.
     */
    fun defaultFor(
      packageName: String,
      env: Map<String, String> = System.getenv(),
      osName: String = System.getProperty("os.name") ?: "",
      home: String = System.getProperty("user.home") ?: ".",
    ): DesktopProfile {
      val base =
        when {
          osName.startsWith("Mac") -> File(home, "Library/Application Support")
          osName.startsWith("Windows") ->
            env["APPDATA"]?.let(::File) ?: File(home, "AppData/Roaming")
          else ->
            env["XDG_DATA_HOME"]?.takeIf { it.isNotEmpty() }?.let(::File)
              ?: File(home, ".local/share")
        }
      return DesktopProfile(File(base, "android-simulator/apps/$packageName"))
    }
  }
}
