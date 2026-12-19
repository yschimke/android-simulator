package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import java.io.File
import kotlin.system.exitProcess

/**
 * `android-simulator self-update [<version>] [--dry-run]`: installs the newest release (or the
 * given one) the way `scripts/install.sh` first installed it, by running that script again.
 *
 * Only an install the script made can update itself this way: it is the only one this process may
 * replace. A `.deb`, `.msi`, `.dmg` or pacman install is told which package manager updates it, and
 * a Gradle `installDist` build is told to rebuild.
 */
internal class SelfUpdateCommand(
  private val args: List<String>,
  private val launcher: File? = DesktopCommand.launcherScript(),
  private val environment: Map<String, String> = System.getenv(),
  /** `$HOME` first, as `install.sh` reads it, then the JVM's own idea of it. */
  private val userHome: File =
    File(environment["HOME"]?.takeIf { it.isNotBlank() } ?: System.getProperty("user.home")),
) {

  fun run() {
    if ("--help" in args || "-h" in args) {
      println(USAGE)
      return
    }
    val version = args.firstOrNull { !it.startsWith("-") }
    val command =
      try {
        command(version)
      } catch (e: IllegalArgumentException) {
        System.err.println("android-simulator: ${e.message}")
        exitProcess(1)
      }
    when (val kind = installKind()) {
      InstallKind.SCRIPT -> {
        if ("--dry-run" in args) {
          println(command.joinToString(" "))
          return
        }
        System.err.println("==> running: ${command.joinToString(" ")}")
        val exit = ProcessBuilder(command).inheritIO().start().waitFor()
        if (exit != 0) exitProcess(exit)
      }
      else -> {
        System.err.println(kind.advice)
        exitProcess(1)
      }
    }
  }

  internal fun command(version: String?): List<String> {
    if (version != null) {
      require(isValidVersion(version)) { "invalid release version: '$version'" }
    }
    return buildList {
      add("bash")
      add("-c")
      add("set -o pipefail; curl -fsSL \"\$1\" | bash -s -- \"\${@:2}\"")
      add("_")
      add(INSTALL_URL)
      if (version != null) add(version)
    }
  }

  internal fun installKind(): InstallKind {
    val home =
      launcher?.absoluteFile?.normalize()?.parentFile?.parentFile ?: return InstallKind.UNKNOWN
    val root =
      environment["ANDROID_SIMULATOR_HOME"]?.let(::File)
        ?: File(environment["XDG_DATA_HOME"]?.let(::File) ?: File(userHome, ".local/share"), NAME)
    return when {
      home.parentFile?.canonicalFile == root.canonicalFile -> InstallKind.SCRIPT
      System.getProperty(DesktopCommand.LAUNCHER_PROPERTY) != null -> InstallKind.PACKAGE
      else -> InstallKind.UNKNOWN
    }
  }

  internal enum class InstallKind(val advice: String) {
    SCRIPT(""),
    PACKAGE(
      "android-simulator: this copy came from an installer package; update it the way it was " +
        "installed (apt for the .deb, pacman for android-simulator-bin, or a newer .msi / .dmg " +
        "from https://github.com/$REPO/releases/latest).",
    ),
    UNKNOWN(
      "android-simulator: this copy was not installed by scripts/install.sh, so it cannot replace " +
        "itself. Install the newest release with:\n  curl -fsSL $INSTALL_URL | bash",
    ),
  }

  internal companion object {
    const val NAME = "android-simulator"
    const val REPO = "yschimke/android-simulator"
    const val INSTALL_URL = "https://raw.githubusercontent.com/$REPO/main/scripts/install.sh"
    private val VERSION_REGEX = Regex("""^v?[0-9]+\.[0-9]+\.[0-9]+(?:[.-][A-Za-z0-9._-]+)?$""")

    internal fun isValidVersion(version: String): Boolean =
      VERSION_REGEX.matches(version) && ".." !in version && '/' !in version

    val USAGE =
      """
      Usage: android-simulator self-update [<version>] [--dry-run]

      Installs the newest android-simulator release (or <version>) over this one, when this copy
      was installed by scripts/install.sh. --dry-run prints the command instead of running it.
      Installer packages (.deb, .msi, .dmg, pacman) update through their package manager.
      """
        .trimIndent()
  }
}
