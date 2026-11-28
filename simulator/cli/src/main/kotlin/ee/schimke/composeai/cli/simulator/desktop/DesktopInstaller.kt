package ee.schimke.composeai.cli.simulator.desktop

import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.time.Instant
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/** The desktop an app is installed into. */
internal enum class DesktopOs {
  LINUX,
  MAC,
  WINDOWS;

  companion object {
    fun of(osName: String = System.getProperty("os.name") ?: ""): DesktopOs =
      when {
        osName.startsWith("Mac") -> MAC
        osName.startsWith("Windows") -> WINDOWS
        else -> LINUX
      }
  }
}

/**
 * What `android-simulator desktop install` wrote for one app, kept beside its profile as
 * `install.json`, so `uninstall` removes exactly that: [files] and [dirs] (a macOS bundle) outside
 * the profile, and the APK copy and icons in it. The app's data (the profile's `data/`) stays
 * unless the uninstall purges it.
 */
@Serializable
internal data class InstallRecord(
  val packageName: String,
  val label: String,
  val versionName: String? = null,
  val versionCode: Long? = null,
  /** The installed copy of the APK, which the launcher runs. */
  val apk: String,
  val os: String,
  /** The launcher entry: a `.desktop` file, an `.app` bundle or a `.lnk`. */
  val launcher: String,
  /** Files written outside the profile. */
  val files: List<String> = emptyList(),
  /** Directories written whole outside the profile (a macOS `.app`). */
  val dirs: List<String> = emptyList(),
  val installedAt: String = "",
  /** The options every launch gets after `--desktop <apk>`; `desktop run` applies them too. */
  val launchArgs: List<String> = emptyList(),
  /** How the launcher opens the APK: `--desktop` (an app) or `open` (a watch face's desk clock). */
  val verb: String = "--desktop",
)

/**
 * Installs APKs as desktop apps for the current user, with no root: each gets a launcher entry the
 * desktop's own app menu, dock or Start menu lists, and that entry runs `android-simulator
 * --desktop <the installed APK>` (and any [InstallOptions.launchArgs]).
 *
 * - **Linux:** `$XDG_DATA_HOME/applications/android-simulator-<package>.desktop` and the icon in
 *   `$XDG_DATA_HOME/icons/hicolor/<n>x<n>/apps/`, the entry's `StartupWMClass` being the X11
 *   `WM_CLASS` the window takes ([DesktopLaunch.wmClass]), so a dock groups the running window with
 *   its launcher.
 * - **macOS:** `~/Applications/<Label>.app`, with an `Info.plist` (bundle id
 *   `ee.schimke.androidsimulator.<package>`), the icon as `.icns`, and a launcher script.
 * - **Windows:** a Start-menu shortcut in `Programs/Android Simulator/<Label>.lnk`, made with
 *   PowerShell's `WScript.Shell`, and an `.ico`.
 *
 * The APK copy, icon and record go in the app's profile directory ([DesktopProfile.defaultFor]),
 * beside its data.
 */
internal class DesktopInstaller(
  private val os: DesktopOs = DesktopOs.of(),
  private val home: File = File(System.getProperty("user.home") ?: "."),
  private val env: Map<String, String> = System.getenv(),
  /** Runs a host tool (PowerShell, `update-desktop-database`); its exit code, or null if absent. */
  private val runTool: (List<String>) -> Int? = ::runQuietly,
  private val log: (String) -> Unit = { System.err.println("android-simulator desktop: $it") },
) {

  class InstallOptions(
    /** The `android-simulator` launcher script the entry runs. */
    val command: File,
    /** Options after `--desktop <apk>` (`--links open`, `--network offline`, …). */
    val launchArgs: List<String> = emptyList(),
    /** In place of the APK's own label. */
    val label: String? = null,
    /** `--desktop` for an app; `open` for a watch face, which opens as a desk clock. */
    val verb: String = "--desktop",
  )

  private val osName =
    when (os) {
      DesktopOs.MAC -> "Mac OS X"
      DesktopOs.WINDOWS -> "Windows"
      DesktopOs.LINUX -> "Linux"
    }

  fun profileOf(packageName: String): DesktopProfile =
    DesktopProfile.defaultFor(packageName, env, osName, home.path)

  private fun recordFile(packageName: String) = File(profileOf(packageName).dir, RECORD)

  /** The base directory holding every app's profile: `…/android-simulator/apps`. */
  fun appsDir(): File = profileOf("x").dir.parentFile

  fun record(packageName: String): InstallRecord? =
    recordFile(packageName)
      .takeIf { it.isFile }
      ?.let {
        runCatching { JSON.decodeFromString(InstallRecord.serializer(), it.readText()) }.getOrNull()
      }

  fun list(): List<InstallRecord> =
    appsDir()
      .listFiles { f -> f.isDirectory }
      .orEmpty()
      .sortedBy { it.name }
      .mapNotNull { record(it.name) }

  /**
   * Copies [apk] into the app's profile and writes its launcher entry; a previous install of the
   * same package is replaced, keeping its data. [info] is [apk]'s.
   */
  fun install(apk: File, info: ApkLauncherInfo, options: InstallOptions): InstallRecord {
    val pkg = info.packageName
    val profile = profileOf(pkg)
    profile.dir.mkdirs()
    val stored = File(profile.dir, APK)
    if (apk.canonicalFile != stored.canonicalFile) {
      val tmp = File(profile.dir, "$APK.new")
      apk.copyTo(tmp, overwrite = true)
      Files.move(tmp.toPath(), stored.toPath(), StandardCopyOption.REPLACE_EXISTING)
    }
    val label = (options.label ?: info.label).replace(Regex("\\s+"), " ").trim().ifEmpty { pkg }
    val previous = record(pkg)
    val entry =
      Entry(
        packageName = pkg,
        label = label,
        versionName = info.versionName,
        versionCode = info.versionCode,
        category = info.category,
        exec =
          listOf(options.command.absolutePath, options.verb, stored.absolutePath) +
            options.launchArgs,
        env = capturedEnv(),
        icon = { size, shape -> ApkIcon.render(info, size, shape) },
      )
    val written =
      when (os) {
        DesktopOs.LINUX -> installLinux(entry)
        DesktopOs.MAC -> installMac(entry, profile)
        DesktopOs.WINDOWS -> installWindows(entry, profile, previous)
      }
    // A launcher the previous install wrote that this one did not (the label changed): gone.
    if (previous != null) {
      (previous.files - written.files.toSet()).forEach { File(it).delete() }
      (previous.dirs - written.dirs.toSet()).forEach { removeBundle(File(it), pkg) }
    }
    val record =
      written.copy(
        versionName = info.versionName,
        versionCode = info.versionCode,
        apk = stored.absolutePath,
        installedAt = Instant.now().toString(),
        launchArgs = options.launchArgs,
        verb = options.verb,
      )
    recordFile(pkg).writeText(JSON.encodeToString(InstallRecord.serializer(), record))
    return record
  }

  /**
   * Removes what [install] wrote for [packageName]: its launcher entry and icons, and the APK copy.
   * Its data stays unless [purge], which removes the whole profile directory. Null when it was not
   * installed (and, with [purge], had no profile either).
   */
  fun uninstall(packageName: String, purge: Boolean): InstallRecord? {
    val profile = profileOf(packageName)
    val record = record(packageName)
    if (record != null) {
      record.files.forEach { File(it).delete() }
      record.dirs.forEach { removeBundle(File(it), packageName) }
      File(profile.dir, APK).delete()
      File(profile.dir, ICON_ICO).delete()
      File(profile.dir, WINDOWS_LAUNCHER).delete()
      recordFile(packageName).delete()
      if (os == DesktopOs.LINUX) refreshLinux()
    }
    if (purge && profile.dir.isDirectory) {
      profile.dir.deleteRecursively()
      return record ?: InstallRecord(packageName, packageName, apk = "", os = "", launcher = "")
    }
    return record
  }

  /** Deletes a macOS bundle, but only one whose Info.plist is this package's. */
  private fun removeBundle(bundle: File, packageName: String) {
    val plist = File(bundle, "Contents/Info.plist")
    if (plist.isFile && plist.readText().contains("<string>${bundleId(packageName)}</string>")) {
      bundle.deleteRecursively()
    }
  }

  /** What a GUI-started launcher would not inherit from this shell: where Java and the SDK are. */
  private fun capturedEnv(): List<Pair<String, String>> = CAPTURED_ENV.mapNotNull { k ->
    env[k]?.takeIf { it.isNotEmpty() }?.let { k to it }
  }

  /** One app's launcher, before it is written for an OS. */
  class Entry(
    val packageName: String,
    val label: String,
    val versionName: String?,
    val versionCode: Long?,
    val category: String?,
    val exec: List<String>,
    val env: List<Pair<String, String>>,
    val icon: (Int, IconShape) -> java.awt.image.BufferedImage,
  ) {
    val id: String
      get() = DesktopLaunch.wmClass(packageName)
  }

  // -----------------------------------------------------------------------------------------------
  // Linux

  private fun dataHome(): File =
    env["XDG_DATA_HOME"]?.takeIf { it.isNotEmpty() }?.let(::File) ?: File(home, ".local/share")

  private fun installLinux(entry: Entry): InstallRecord {
    val icons = File(dataHome(), "icons/hicolor")
    val files = mutableListOf<String>()
    for (size in IconFiles.HICOLOR_SIZES) {
      val file = File(icons, "${size}x$size/apps/${entry.id}.png")
      file.parentFile.mkdirs()
      file.writeBytes(IconFiles.png(entry.icon(size, IconShape.CIRCLE)))
      files += file.absolutePath
    }
    val desktop = File(dataHome(), "applications/${entry.id}.desktop")
    desktop.parentFile.mkdirs()
    desktop.writeText(DesktopEntries.desktopEntry(entry))
    files += desktop.absolutePath
    refreshLinux()
    return InstallRecord(
      entry.packageName,
      entry.label,
      apk = "",
      os = "linux",
      launcher = desktop.absolutePath,
      files = files,
    )
  }

  private fun refreshLinux() {
    runTool(listOf("update-desktop-database", "-q", File(dataHome(), "applications").path))
  }

  // -----------------------------------------------------------------------------------------------
  // macOS

  private fun installMac(entry: Entry, profile: DesktopProfile): InstallRecord {
    val apps = File(home, "Applications")
    val bundle = File(apps, DesktopEntries.fileName(entry.label) + ".app")
    // Another app's bundle of the same name is not ours to replace.
    val plist = File(bundle, "Contents/Info.plist")
    if (
      plist.isFile && !plist.readText().contains("<string>${bundleId(entry.packageName)}</string>")
    ) {
      throw IllegalStateException("$bundle exists and is another app's; install with --name")
    }
    bundle.deleteRecursively()
    val contents = File(bundle, "Contents")
    val resources = File(contents, "Resources").also { it.mkdirs() }
    val macos = File(contents, "MacOS").also { it.mkdirs() }
    val icns = File(resources, "AppIcon.icns")
    icns.writeBytes(IconFiles.icns { entry.icon(it, IconShape.MAC) })
    File(contents, "Info.plist").writeText(DesktopEntries.infoPlist(entry))
    File(contents, "PkgInfo").writeText("APPL????")
    val launcher = File(macos, DesktopEntries.MAC_EXECUTABLE)
    launcher.writeText(DesktopEntries.macLauncher(entry, icns))
    launcher.setExecutable(true, false)
    profile.dir.mkdirs()
    return InstallRecord(
      entry.packageName,
      entry.label,
      apk = "",
      os = "macos",
      launcher = bundle.absolutePath,
      dirs = listOf(bundle.absolutePath),
    )
  }

  // -----------------------------------------------------------------------------------------------
  // Windows

  private fun installWindows(
    entry: Entry,
    profile: DesktopProfile,
    previous: InstallRecord?,
  ): InstallRecord {
    val appData = env["APPDATA"]?.let(::File) ?: File(home, "AppData/Roaming")
    val folder = File(appData, "Microsoft/Windows/Start Menu/Programs/Android Simulator")
    val lnk = File(folder, DesktopEntries.fileName(entry.label) + ".lnk")
    // Another package's shortcut of the same name (a release and a debug build) is not ours to
    // replace, nor to remove on uninstall.
    if (lnk.exists() && previous?.files?.contains(lnk.absolutePath) != true) {
      throw IllegalStateException("$lnk exists and is another app's; install with --name")
    }
    folder.mkdirs()
    profile.dir.mkdirs()
    val ico = File(profile.dir, ICON_ICO)
    ico.writeBytes(IconFiles.ico { entry.icon(it, IconShape.CIRCLE) })
    // A shortcut cannot set environment variables: a wrapper restores the captured ones.
    val launcher = File(profile.dir, WINDOWS_LAUNCHER)
    launcher.writeText(DesktopEntries.windowsLauncher(entry))
    val script = DesktopEntries.windowsShortcutScript(entry, lnk, ico, launcher, profile.dir)
    val exit = runTool(listOf("powershell", "-NoProfile", "-NonInteractive", "-Command", script))
    if (exit != 0 || !lnk.isFile) {
      throw IllegalStateException(
        "PowerShell could not write the Start menu shortcut $lnk" +
          if (exit == null) " (no powershell on PATH)" else " (exit $exit)",
      )
    }
    return InstallRecord(
      entry.packageName,
      entry.label,
      apk = "",
      os = "windows",
      launcher = lnk.absolutePath,
      files = listOf(lnk.absolutePath),
    )
  }

  companion object {
    const val RECORD = "install.json"
    const val APK = "app.apk"
    const val ICON_ICO = "icon.ico"
    const val WINDOWS_LAUNCHER = "launch.cmd"

    /** Passed on to the launcher when set here: Java for the CLI and the simulator, the SDK. */
    val CAPTURED_ENV =
      listOf("JAVA_HOME", "COMPOSE_PREVIEW_SIMULATOR_JAVA", "ANDROID_HOME", "ANDROID_SDK_ROOT")

    private val JSON = Json {
      prettyPrint = true
      ignoreUnknownKeys = true
    }

    /** A package's macOS bundle id: Apple allows letters, digits, `-` and `.`. */
    fun bundleId(packageName: String): String =
      "ee.schimke.androidsimulator." + packageName.replace(Regex("[^A-Za-z0-9.-]"), "-")

    private fun runQuietly(command: List<String>): Int? = runCatching {
      val process =
        ProcessBuilder(command)
          .redirectErrorStream(true)
          .redirectOutput(ProcessBuilder.Redirect.DISCARD)
          .start()
      process.waitFor()
    }
      .getOrNull()
  }
}
