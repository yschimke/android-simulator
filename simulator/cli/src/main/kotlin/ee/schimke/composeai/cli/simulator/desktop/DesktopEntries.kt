package ee.schimke.composeai.cli.simulator.desktop

import java.io.File

/**
 * The text of each OS's launcher entry for an installed app ([DesktopInstaller.Entry]): a
 * freedesktop `.desktop` file, a macOS bundle's `Info.plist` and launcher script, and the
 * PowerShell that makes a Windows shortcut. Kept apart from the installer so tests can read exactly
 * what it writes.
 */
internal object DesktopEntries {

  /** The bundle's `CFBundleExecutable`: a shell script in `Contents/MacOS`. */
  const val MAC_EXECUTABLE = "android-simulator-launcher"

  /** `android:appCategory` to freedesktop categories (a main category, then additional ones). */
  private val LINUX_CATEGORIES =
    mapOf(
      "game" to "Game;",
      "audio" to "AudioVideo;Audio;",
      "video" to "AudioVideo;Video;",
      "image" to "Graphics;",
      "social" to "Network;",
      "news" to "Network;News;",
      "maps" to "Utility;Maps;",
      "productivity" to "Office;",
      "accessibility" to "Utility;Accessibility;",
    )

  /** `android:appCategory` to `LSApplicationCategoryType`. */
  private val MAC_CATEGORIES =
    mapOf(
      "game" to "public.app-category.games",
      "audio" to "public.app-category.music",
      "video" to "public.app-category.video",
      "image" to "public.app-category.photography",
      "social" to "public.app-category.social-networking",
      "news" to "public.app-category.news",
      "maps" to "public.app-category.navigation",
      "productivity" to "public.app-category.productivity",
    )

  /** The freedesktop entry, valid for `desktop-file-validate`. */
  fun desktopEntry(entry: DesktopInstaller.Entry): String {
    val exec =
      (if (entry.env.isEmpty()) emptyList()
        else listOf("env") + entry.env.map { (k, v) -> "$k=$v" })
        .plus(entry.exec)
        .joinToString(" ", transform = ::execArg)
    return buildString {
      appendLine("[Desktop Entry]")
      appendLine("Type=Application")
      appendLine("Version=1.5")
      appendLine("Name=${string(entry.label)}")
      appendLine("Comment=${string("${entry.label}, an Android app run by android-simulator")}")
      appendLine("Exec=$exec")
      appendLine("Icon=${entry.id}")
      appendLine("Terminal=false")
      appendLine("Categories=${LINUX_CATEGORIES[entry.category] ?: "Utility;"}")
      appendLine("StartupWMClass=${entry.id}")
      appendLine("X-AndroidSimulator-Package=${entry.packageName}")
      entry.versionName?.let { appendLine("X-AndroidSimulator-Version=${string(it)}") }
    }
  }

  /** A `string` value: no line breaks, and a backslash escaped. */
  private fun string(value: String): String =
    value.replace("\\", "\\\\").replace("\n", " ").replace("\r", " ").replace("\t", " ")

  private const val RESERVED = " \t\n\"'\\><~|&;$*?#()`"

  /**
   * One argument of `Exec`: quoted when it holds a reserved character, with `"`, `` ` ``, `$` and
   * `\` escaped inside the quotes; `%` doubled (a literal, not a field code); and then escaped once
   * more as a `string` value, so a backslash in a quoted argument is four.
   */
  internal fun execArg(arg: String): String {
    require('\n' !in arg && '\r' !in arg) { "a launcher argument cannot hold a line break" }
    val quoted =
      if (arg.isEmpty() || arg.any { it in RESERVED }) {
        "\"" +
          arg.replace("\\", "\\\\").replace("\"", "\\\"").replace("`", "\\`").replace("$", "\\$") +
          "\""
      } else arg
    return quoted.replace("%", "%%").replace("\\", "\\\\")
  }

  /** A launcher entry's file name: the label without the characters file systems refuse. */
  fun fileName(label: String): String =
    label
      .replace(Regex("[\\\\/:*?\"<>|\\p{Cntrl}]"), " ")
      .replace(Regex("\\s+"), " ")
      .trim()
      .trim('.')
      .ifEmpty { "Android app" }

  private fun xml(value: String): String =
    value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;").replace("\"", "&quot;")

  /**
   * A version macOS accepts in `CFBundleShortVersionString`: up to three dot-separated numbers,
   * taken from the start of the app's `versionName`.
   */
  internal fun shortVersion(versionName: String?): String =
    versionName?.let { Regex("^\\d+(\\.\\d+){0,2}").find(it.trim())?.value } ?: "1.0"

  fun infoPlist(entry: DesktopInstaller.Entry): String = buildString {
    fun key(k: String, v: String) {
      appendLine("  <key>$k</key>")
      appendLine("  <string>${xml(v)}</string>")
    }
    appendLine("""<?xml version="1.0" encoding="UTF-8"?>""")
    appendLine(
      """<!DOCTYPE plist PUBLIC "-//Apple//DTD PLIST 1.0//EN" "http://www.apple.com/DTDs/PropertyList-1.0.dtd">""",
    )
    appendLine("""<plist version="1.0">""")
    appendLine("<dict>")
    key("CFBundleDevelopmentRegion", "en")
    key("CFBundleDisplayName", entry.label)
    key("CFBundleExecutable", MAC_EXECUTABLE)
    key("CFBundleIconFile", "AppIcon")
    key("CFBundleIdentifier", DesktopInstaller.bundleId(entry.packageName))
    key("CFBundleInfoDictionaryVersion", "6.0")
    key("CFBundleName", entry.label)
    key("CFBundlePackageType", "APPL")
    key("CFBundleShortVersionString", shortVersion(entry.versionName))
    key("CFBundleVersion", (entry.versionCode ?: 1L).toString())
    MAC_CATEGORIES[entry.category]?.let { key("LSApplicationCategoryType", it) }
    appendLine("  <key>NSHighResolutionCapable</key>")
    appendLine("  <true/>")
    appendLine("</dict>")
    appendLine("</plist>")
  }

  private fun sh(value: String): String = "'" + value.replace("'", "'\\''") + "'"

  /**
   * The bundle's executable: exports where Java and the SDK were when it was installed (an app
   * opened from the Finder does not get the shell's environment), names the Dock's icon and title,
   * and runs the simulator in its place.
   */
  fun macLauncher(entry: DesktopInstaller.Entry, icns: File): String = buildString {
    appendLine("#!/bin/sh")
    appendLine("# Written by `android-simulator desktop install`; removed by")
    appendLine("# `android-simulator desktop uninstall ${entry.packageName}`.")
    for ((k, v) in entry.env) appendLine("export $k=${sh(v)}")
    // The start script splits these options as xargs does: double quotes keep each one whole.
    val name = entry.label.replace(Regex("[\"'\\\\$`]"), "")
    val dock = "\"-Xdock:name=$name\" \"-Xdock:icon=${icns.absolutePath.replace("\"", "")}\""
    appendLine("ANDROID_SIMULATOR_OPTS=${sh(dock)}\" \${ANDROID_SIMULATOR_OPTS:-}\"")
    appendLine("export ANDROID_SIMULATOR_OPTS")
    appendLine("exec " + entry.exec.joinToString(" ", transform = ::sh) + " \"\$@\"")
  }

  private fun ps(value: String): String = "'" + value.replace("'", "''") + "'"

  /**
   * One token of a `cmd` line, always double-quoted: inside quotes `&`, `|`, `<`, `>`, `^`, `(` and
   * `)` are literal, so a path holding one is not split into commands. `%` is doubled, so it is not
   * read as a variable, and a `"` is doubled, as batch files take it.
   */
  internal fun cmdArg(value: String): String =
    "\"" + value.replace("%", "%%").replace("\"", "\"\"") + "\""

  /**
   * The Windows launcher the shortcut runs: sets where Java and the SDK were at install (a shortcut
   * cannot), then calls the simulator's batch file with the installed APK.
   */
  fun windowsLauncher(entry: DesktopInstaller.Entry): String = buildString {
    // The start script (`android-simulator.bat`), or an installer's `android-simulator.exe`.
    val bat =
      entry.exec.first().let {
        if (it.endsWith(".bat", ignoreCase = true) || it.endsWith(".exe", ignoreCase = true)) it
        else "$it.bat"
      }
    append("@echo off\r\n")
    // The file is UTF-8; cmd reads a batch file a line at a time in the console's code page, so
    // switching it first makes the paths below (a non-ASCII user name) read as written.
    append("chcp 65001 >nul\r\n")
    append("rem Written by `android-simulator desktop install`; removed by\r\n")
    append("rem `android-simulator desktop uninstall ${entry.packageName}`.\r\n")
    for ((k, v) in entry.env) append("set ${cmdArg("$k=$v")}\r\n")
    val args = entry.exec.drop(1).joinToString(" ", transform = ::cmdArg)
    append("call ${cmdArg(File(bat).absolutePath)} $args %*\r\n")
  }

  /** PowerShell that writes the Start menu shortcut [lnk], which runs [launcher]. */
  fun windowsShortcutScript(
    entry: DesktopInstaller.Entry,
    lnk: File,
    ico: File,
    launcher: File,
    workingDir: File,
  ): String =
    listOf(
        "\$ErrorActionPreference = 'Stop'",
        "\$shell = New-Object -ComObject WScript.Shell",
        "\$link = \$shell.CreateShortcut(${ps(lnk.absolutePath)})",
        "\$link.TargetPath = ${ps(launcher.absolutePath)}",
        "\$link.IconLocation = ${ps(ico.absolutePath + ",0")}",
        "\$link.WorkingDirectory = ${ps(workingDir.absolutePath)}",
        "\$link.Description = ${ps(entry.label)}",
        // Minimized: the batch file's console stays out of the way of the app's window.
        "\$link.WindowStyle = 7",
        "\$link.Save()",
      )
      .joinToString("; ")
}
