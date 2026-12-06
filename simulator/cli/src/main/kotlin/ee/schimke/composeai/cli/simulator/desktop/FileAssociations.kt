package ee.schimke.composeai.cli.simulator.desktop

import java.io.File
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json

/**
 * `android-simulator open --register`: android-simulator as an "Open with" choice for `.apk` files,
 * for the current user and without root. A file manager then runs `android-simulator open
 * <file.apk>`, which opens a watch face as a desk clock and anything else as a desktop app
 * ([OpenCommand]).
 * - **Linux:** `$XDG_DATA_HOME/applications/android-simulator-open.desktop` with
 *   `MimeType=application/vnd.android.package-archive` and `NoDisplay=true` (in "Open with", not
 *   the app menu), and the MIME type's `*.apk` glob in `$XDG_DATA_HOME/mime/packages/` for a system
 *   without it. `--default` also makes it the type's default (`xdg-mime default`).
 * - **macOS:** `~/Applications/Android Simulator.app`, whose `Info.plist` declares the
 *   `com.android.package-archive` type (`.apk`) and that it opens it (`CFBundleDocumentTypes`,
 *   `LSHandlerRank` `Alternate`: offered, never taking over), registered with `lsregister`. The
 *   Finder sends the file as an Apple Event, which the launcher's JVM receives ([OpenCommand]).
 * - **Windows:** a ProgID `AndroidSimulator.apk` under `HKCU\Software\Classes`, whose open command
 *   is `open.cmd "%1"`, listed in `.apk\OpenWithProgids`. `--default` also sets it as `.apk`'s
 *   class, which applies until the user picks another app ("Always use this app" wins).
 *
 * It also makes android-simulator the handler of `android-simulator://` links, which the
 * simulator's web viewer opens to continue a session on the desktop (`remote handoff`): a second
 * `.desktop` entry for `x-scheme-handler/android-simulator` on Linux, `CFBundleURLTypes` on macOS
 * (the launcher's JVM receives the link as an Apple Event), and a URL protocol key on Windows.
 *
 * What was written is kept in `associations.json` beside the installed apps, so [unregister]
 * removes exactly that.
 */
internal class FileAssociations(
  private val os: DesktopOs = DesktopOs.of(),
  private val home: File = File(System.getProperty("user.home") ?: "."),
  private val env: Map<String, String> = System.getenv(),
  private val runTool: (List<String>) -> Int? = ::runQuietly,
  private val installer: DesktopInstaller = DesktopInstaller(os, home, env, runTool),
) {

  @Serializable
  data class Record(
    val os: String,
    val command: String,
    val files: List<String> = emptyList(),
    val dirs: List<String> = emptyList(),
    /** Windows registry keys written, removed whole by [unregister]. */
    val keys: List<String> = emptyList(),
    /** Windows: `.apk\OpenWithProgids` values written. */
    val values: List<Pair<String, String>> = emptyList(),
    val isDefault: Boolean = false,
  )

  private fun recordFile() = File(installer.appsDir().parentFile, RECORD)

  fun record(): Record? =
    recordFile()
      .takeIf { it.isFile }
      ?.let {
        runCatching { JSON.decodeFromString(Record.serializer(), it.readText()) }.getOrNull()
      }

  /** Registers [command] (the `android-simulator` start script); [makeDefault] for `--default`. */
  fun register(command: File, makeDefault: Boolean): Record {
    record()?.let { unregister() }
    val env =
      DesktopInstaller.CAPTURED_ENV.mapNotNull { k ->
        env[k]?.takeIf { it.isNotEmpty() }?.let { k to it }
      }
    val record =
      when (os) {
        DesktopOs.LINUX -> registerLinux(command, env, makeDefault)
        DesktopOs.MAC -> registerMac(command, env)
        DesktopOs.WINDOWS -> registerWindows(command, env, makeDefault)
      }
    recordFile().parentFile.mkdirs()
    recordFile().writeText(JSON.encodeToString(Record.serializer(), record))
    return record
  }

  /** Removes what [register] wrote; null when nothing was registered. */
  fun unregister(): Record? {
    val record = record() ?: return null
    record.files.forEach { File(it).delete() }
    record.dirs.forEach { dir ->
      val plist = File(dir, "Contents/Info.plist")
      if (plist.isFile && plist.readText().contains(BUNDLE_ID)) {
        runTool(listOf(LSREGISTER, "-u", dir))
        File(dir).deleteRecursively()
      }
    }
    for ((key, name) in record.values) {
      runTool(listOf("reg", "delete", key, "/v", name, "/f"))
    }
    for (key in record.keys) runTool(listOf("reg", "delete", key, "/f"))
    if (record.isDefault && os == DesktopOs.WINDOWS) {
      runTool(listOf("reg", "delete", "$CLASSES\\.apk", "/ve", "/f"))
    }
    if (os == DesktopOs.LINUX) refreshLinux()
    recordFile().delete()
    return record
  }

  // ---- Linux -----------------------------------------------------------------------------------

  private fun dataHome(): File =
    env["XDG_DATA_HOME"]?.takeIf { it.isNotEmpty() }?.let(::File) ?: File(home, ".local/share")

  private fun registerLinux(
    command: File,
    env: List<Pair<String, String>>,
    makeDefault: Boolean,
  ): Record {
    val desktop = File(dataHome(), "applications/$DESKTOP_ID")
    desktop.parentFile.mkdirs()
    desktop.writeText(desktopEntry(command, env))
    val mime = File(dataHome(), "mime/packages/android-simulator-apk.xml")
    mime.parentFile.mkdirs()
    mime.writeText(MIME_XML)
    val handoff = File(dataHome(), "applications/$HANDOFF_DESKTOP_ID")
    handoff.writeText(handoffDesktopEntry(command, env))
    refreshLinux()
    // The scheme is android-simulator's own: no other app handles it.
    runTool(listOf("xdg-mime", "default", HANDOFF_DESKTOP_ID, HANDOFF_MIME))
    val isDefault =
      makeDefault && runTool(listOf("xdg-mime", "default", DESKTOP_ID, MIME_TYPE)) == 0
    return Record(
      "linux",
      command.absolutePath,
      files = listOf(desktop.absolutePath, mime.absolutePath, handoff.absolutePath),
      isDefault = isDefault,
    )
  }

  private fun refreshLinux() {
    runTool(listOf("update-mime-database", File(dataHome(), "mime").path))
    runTool(listOf("update-desktop-database", "-q", File(dataHome(), "applications").path))
  }

  // ---- macOS -----------------------------------------------------------------------------------

  private fun registerMac(command: File, env: List<Pair<String, String>>): Record {
    val bundle = File(home, "Applications/$MAC_BUNDLE")
    val plistFile = File(bundle, "Contents/Info.plist")
    if (plistFile.isFile && !plistFile.readText().contains(BUNDLE_ID)) {
      throw IllegalStateException("$bundle exists and is not android-simulator's")
    }
    bundle.deleteRecursively()
    val contents = File(bundle, "Contents")
    File(contents, "Resources").mkdirs()
    val macos = File(contents, "MacOS").also { it.mkdirs() }
    plistFile.writeText(infoPlist())
    File(contents, "PkgInfo").writeText("APPL????")
    val launcher = File(macos, DesktopEntries.MAC_EXECUTABLE)
    launcher.writeText(macLauncher(command, env))
    launcher.setExecutable(true, false)
    runTool(listOf(LSREGISTER, "-f", bundle.absolutePath))
    return Record("macos", command.absolutePath, dirs = listOf(bundle.absolutePath))
  }

  // ---- Windows ---------------------------------------------------------------------------------

  private fun registerWindows(
    command: File,
    env: List<Pair<String, String>>,
    makeDefault: Boolean,
  ): Record {
    val launcher = File(installer.appsDir().parentFile, "open.cmd")
    launcher.parentFile.mkdirs()
    launcher.writeText(windowsLauncher(command, env))
    val commands = windowsCommands(launcher, makeDefault)
    for (c in commands) {
      val exit = runTool(c)
      check(exit == 0) {
        "could not write the registry (${c.joinToString(" ")})" +
          if (exit == null) ": no reg.exe on PATH" else ": exit $exit"
      }
    }
    return Record(
      "windows",
      command.absolutePath,
      files = listOf(launcher.absolutePath),
      keys = listOf("$CLASSES\\$PROG_ID", "$CLASSES\\$SCHEME"),
      values = listOf("$CLASSES\\.apk\\OpenWithProgids" to PROG_ID),
      isDefault = makeDefault,
    )
  }

  companion object {
    const val MIME_TYPE = "application/vnd.android.package-archive"
    const val DESKTOP_ID = "android-simulator-open.desktop"
    const val MAC_BUNDLE = "Android Simulator.app"
    const val BUNDLE_ID = "ee.schimke.androidsimulator.open"
    const val UTI = "com.android.package-archive"
    const val PROG_ID = "AndroidSimulator.apk"
    const val CLASSES = "HKCU\\Software\\Classes"
    const val RECORD = "associations.json"
    /** The links the web viewer opens to continue a session here (`remote handoff`). */
    const val SCHEME = "android-simulator"
    const val HANDOFF_DESKTOP_ID = "android-simulator-handoff.desktop"
    const val HANDOFF_MIME = "x-scheme-handler/$SCHEME"
    private const val LSREGISTER =
      "/System/Library/Frameworks/CoreServices.framework/Frameworks/LaunchServices.framework/Support/lsregister"

    private val JSON = Json {
      prettyPrint = true
      ignoreUnknownKeys = true
    }

    /** The freedesktop entry: an "Open with" choice for APKs, not an app of the menu. */
    fun desktopEntry(command: File, env: List<Pair<String, String>>): String {
      val exec =
        ((if (env.isEmpty()) emptyList() else listOf("env") + env.map { (k, v) -> "$k=$v" }) +
            listOf(command.absolutePath, "open"))
          .joinToString(" ", transform = DesktopEntries::execArg) + " %f"
      return buildString {
        appendLine("[Desktop Entry]")
        appendLine("Type=Application")
        appendLine("Version=1.5")
        appendLine("Name=Android Simulator")
        appendLine("GenericName=Android app runner")
        appendLine("Comment=Open an Android app in a window, or a watch face as a desk clock")
        appendLine("Exec=$exec")
        appendLine("Icon=application-vnd.android.package-archive")
        appendLine("Terminal=false")
        appendLine("NoDisplay=true")
        appendLine("MimeType=$MIME_TYPE;")
        appendLine("Categories=Utility;")
      }
    }

    /** The freedesktop entry for `android-simulator://` links: `open <link>`, a handoff. */
    fun handoffDesktopEntry(command: File, env: List<Pair<String, String>>): String {
      val exec =
        ((if (env.isEmpty()) emptyList() else listOf("env") + env.map { (k, v) -> "$k=$v" }) +
            listOf(command.absolutePath, "open"))
          .joinToString(" ", transform = DesktopEntries::execArg) + " %u"
      return buildString {
        appendLine("[Desktop Entry]")
        appendLine("Type=Application")
        appendLine("Version=1.5")
        appendLine("Name=Android Simulator")
        appendLine("Comment=Continue a simulator session from the browser")
        appendLine("Exec=$exec")
        appendLine("Terminal=false")
        appendLine("NoDisplay=true")
        appendLine("MimeType=$HANDOFF_MIME;")
      }
    }

    /** `*.apk` as [MIME_TYPE], for a system whose shared-mime-info lacks it. */
    val MIME_XML =
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <mime-info xmlns="http://www.freedesktop.org/standards/shared-mime-info">
        <mime-type type="$MIME_TYPE">
          <comment>Android package</comment>
          <sub-class-of type="application/zip"/>
          <generic-icon name="application-x-executable"/>
          <glob pattern="*.apk"/>
        </mime-type>
      </mime-info>
      """
        .trimIndent() + "\n"

    fun infoPlist(): String =
      """
      <?xml version="1.0" encoding="UTF-8"?>
      <!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">
      <plist version="1.0">
      <dict>
        <key>CFBundleDevelopmentRegion</key>
        <string>en</string>
        <key>CFBundleDisplayName</key>
        <string>Android Simulator</string>
        <key>CFBundleExecutable</key>
        <string>${DesktopEntries.MAC_EXECUTABLE}</string>
        <key>CFBundleIdentifier</key>
        <string>$BUNDLE_ID</string>
        <key>CFBundleInfoDictionaryVersion</key>
        <string>6.0</string>
        <key>CFBundleName</key>
        <string>Android Simulator</string>
        <key>CFBundlePackageType</key>
        <string>APPL</string>
        <key>CFBundleShortVersionString</key>
        <string>1.0</string>
        <key>CFBundleVersion</key>
        <string>1</string>
        <key>LSUIElement</key>
        <false/>
        <key>NSHighResolutionCapable</key>
        <true/>
        <key>CFBundleDocumentTypes</key>
        <array>
          <dict>
            <key>CFBundleTypeName</key>
            <string>Android package</string>
            <key>CFBundleTypeRole</key>
            <string>Viewer</string>
            <key>LSHandlerRank</key>
            <string>Alternate</string>
            <key>LSItemContentTypes</key>
            <array>
              <string>$UTI</string>
            </array>
          </dict>
        </array>
        <key>CFBundleURLTypes</key>
        <array>
          <dict>
            <key>CFBundleURLName</key>
            <string>Android Simulator handoff</string>
            <key>CFBundleURLSchemes</key>
            <array>
              <string>$SCHEME</string>
            </array>
          </dict>
        </array>
        <key>UTImportedTypeDeclarations</key>
        <array>
          <dict>
            <key>UTTypeIdentifier</key>
            <string>$UTI</string>
            <key>UTTypeDescription</key>
            <string>Android package</string>
            <key>UTTypeConformsTo</key>
            <array>
              <string>public.data</string>
              <string>public.archive</string>
            </array>
            <key>UTTypeTagSpecification</key>
            <dict>
              <key>public.filename-extension</key>
              <array>
                <string>apk</string>
              </array>
              <key>public.mime-type</key>
              <array>
                <string>$MIME_TYPE</string>
              </array>
            </dict>
          </dict>
        </array>
      </dict>
      </plist>
      """
        .trimIndent() + "\n"

    private fun sh(value: String): String = "'" + value.replace("'", "'\\''") + "'"

    /**
     * The bundle's executable: the environment of the install, then the simulator's `open` in its
     * place (`exec`), so the Finder's open-document event reaches the JVM, which takes it as the
     * APK to open.
     */
    fun macLauncher(command: File, env: List<Pair<String, String>>): String = buildString {
      appendLine("#!/bin/sh")
      appendLine("# Written by `android-simulator open --register`; removed by `--unregister`.")
      for ((k, v) in env) appendLine("export $k=${sh(v)}")
      appendLine("exec ${sh(command.absolutePath)} open \"\$@\"")
    }

    /** `open.cmd`: the environment of the install, then `android-simulator.bat open <file>`. */
    fun windowsLauncher(command: File, env: List<Pair<String, String>>): String = buildString {
      val bat = command.absolutePath.let { if (it.endsWith(".bat")) it else "$it.bat" }
      append("@echo off\r\n")
      append("chcp 65001 >nul\r\n")
      append("rem Written by `android-simulator open --register`; removed by `--unregister`.\r\n")
      for ((k, v) in env) append("set ${DesktopEntries.cmdArg("$k=$v")}\r\n")
      append("call ${DesktopEntries.cmdArg(bat)} open %*\r\n")
    }

    /** The `reg add` commands that make the ProgID and list it for `.apk`. */
    fun windowsCommands(launcher: File, makeDefault: Boolean): List<List<String>> =
      listOfNotNull(
        listOf("reg", "add", "$CLASSES\\$PROG_ID", "/ve", "/d", "Android package", "/f"),
        listOf(
          "reg",
          "add",
          "$CLASSES\\$PROG_ID\\shell\\open",
          "/v",
          "FriendlyAppName",
          "/d",
          "Android Simulator",
          "/f",
        ),
        listOf(
          "reg",
          "add",
          "$CLASSES\\$PROG_ID\\shell\\open\\command",
          "/ve",
          "/d",
          "\"${launcher.absolutePath}\" \"%1\"",
          "/f",
        ),
        listOf("reg", "add", "$CLASSES\\.apk\\OpenWithProgids", "/v", PROG_ID, "/d", "", "/f"),
        // android-simulator:// links, from the web viewer's "Continue on desktop".
        listOf("reg", "add", "$CLASSES\\$SCHEME", "/ve", "/d", "URL:Android Simulator", "/f"),
        listOf("reg", "add", "$CLASSES\\$SCHEME", "/v", "URL Protocol", "/d", "", "/f"),
        listOf(
          "reg",
          "add",
          "$CLASSES\\$SCHEME\\shell\\open\\command",
          "/ve",
          "/d",
          "\"${launcher.absolutePath}\" \"%1\"",
          "/f",
        ),
        if (makeDefault) listOf("reg", "add", "$CLASSES\\.apk", "/ve", "/d", PROG_ID, "/f")
        else null,
      )

    private fun runQuietly(command: List<String>): Int? = runCatching {
      ProcessBuilder(command)
        .redirectErrorStream(true)
        .redirectOutput(ProcessBuilder.Redirect.DISCARD)
        .start()
        .waitFor()
    }
      .getOrNull()
  }
}
