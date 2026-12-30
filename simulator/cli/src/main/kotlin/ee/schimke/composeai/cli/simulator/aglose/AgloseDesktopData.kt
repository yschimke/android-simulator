package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.DesktopProfile
import ee.schimke.composeai.simulator.launch.AppDataArchive
import java.io.File
import java.nio.file.FileVisitResult
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.SimpleFileVisitor
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * An installed app's data on apksim. Each engine saves it in a layout of its own, so apksim's is a
 * profile inside the app's ([of]), beside the simulator's snapshot, which it never changes. An app
 * that has run only in the simulator starts from a copy of what it kept there ([adopt]).
 */
internal object AgloseDesktopData {
  /** apksim's own profile of the app that [profile] is of. */
  fun of(profile: DesktopProfile): DesktopProfile = DesktopProfile(File(profile.dir, FOLDER))

  /**
   * Whether an app has data in [simulator] that [adopt] cannot take over, and none on [apksim] yet:
   * a move there would sign the person out of it.
   */
  fun staysBehind(simulator: DesktopProfile, apksim: DesktopProfile): Boolean =
    !apksim.hasSnapshot() && simulator.hasSnapshot() && hasKeys(File(simulator.snapshot, KEYS))

  /**
   * Copies [simulator]'s data of the app [pkg] into [apksim], when that has none. Returns what to
   * tell the person, or null when there was nothing to copy.
   */
  fun adopt(simulator: DesktopProfile, apksim: DesktopProfile, pkg: String): String? {
    if (apksim.hasSnapshot() || !simulator.hasSnapshot()) return null
    val from = simulator.snapshot
    // The simulator's keys are not apksim's to read, and what they encrypted is lost without them:
    // a new start is better than an app that cannot open its own files.
    if (hasKeys(File(from, KEYS))) {
      return "$pkg starts new on apksim: its data in the simulator is encrypted with keys that " +
        "apksim cannot take over. The simulator still has it."
    }
    val to = apksim.prepareSave()
    try {
      Files.createDirectories(to.toPath())
      copy(File(from, "data"), File(to, "data"))
      File(to, "data").mkdirs()
      copy(File(from, "external"), File(to, "device/sdcard"))
      File(to, AgloseSnapshots.ABOUT)
        .writeText(buildJsonObject { put("package", pkg) }.toString() + "\n")
    } catch (e: Exception) {
      apksim.abandon(to)
      throw e
    }
    apksim.commit(to)
    return "$pkg starts on apksim with a copy of its data in the simulator; from now on each " +
      "keeps its own"
  }

  /**
   * Puts the app data [zip] a simulator server handed over (null: none) where the engine it is of
   * has it, and returns that engine's profile, [simulator] or its [of]. The other forgets where it
   * came from: which of them runs the app is decided by the last handoff.
   */
  fun handedOver(simulator: DesktopProfile, zip: ByteArray?): DesktopProfile {
    val apksim = of(simulator)
    val isApksims = zip != null && AppDataArchive.layoutOf(zip) == AppDataArchive.Layout.APKSIM
    val (to, other) = if (isApksims) apksim to simulator else simulator to apksim
    zip?.let(to::restoreFrom)
    other.originFile.delete()
    other.resumeFile.delete()
    return to
  }

  private fun hasKeys(file: File): Boolean =
    file.isFile &&
      runCatching { Json.parseToJsonElement(file.readText()) as JsonObject }
        .map { it.isNotEmpty() }
        // Not to be read is not the same as none.
        .getOrDefault(true)

  /** The app wrote these files, so a link among them is copied as one and never followed. */
  private fun copy(from: File, to: File) {
    val root = from.toPath()
    if (!Files.isDirectory(root, LinkOption.NOFOLLOW_LINKS)) return
    fun target(path: Path): Path = to.toPath().resolve(root.relativize(path))
    Files.walkFileTree(
      root,
      object : SimpleFileVisitor<Path>() {
        override fun preVisitDirectory(dir: Path, attrs: BasicFileAttributes): FileVisitResult {
          Files.createDirectories(target(dir))
          return FileVisitResult.CONTINUE
        }

        override fun visitFile(file: Path, attrs: BasicFileAttributes): FileVisitResult {
          if (attrs.isRegularFile || attrs.isSymbolicLink) {
            Files.copy(
              file,
              target(file),
              LinkOption.NOFOLLOW_LINKS,
              StandardCopyOption.COPY_ATTRIBUTES,
            )
          }
          return FileVisitResult.CONTINUE
        }
      },
    )
  }

  private const val FOLDER = "apksim"

  /** The simulator's AndroidKeyStoreProvider.SNAPSHOT_FILE. */
  private const val KEYS = "keystore.json"
}
