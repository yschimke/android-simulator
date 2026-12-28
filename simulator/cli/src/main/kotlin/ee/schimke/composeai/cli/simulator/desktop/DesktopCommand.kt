package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.cli.simulator.AndroidSimulatorCommand
import ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment
import ee.schimke.composeai.cli.simulator.SimulatorRuntimeSupport
import ee.schimke.composeai.cli.simulator.SplitApks
import ee.schimke.composeai.cli.simulator.aglose.AgloseBridge
import ee.schimke.composeai.cli.simulator.aglose.AgloseDesktop
import ee.schimke.composeai.cli.simulator.aglose.AgloseInstall
import ee.schimke.composeai.cli.simulator.flagValue
import ee.schimke.composeai.io.composeAiCacheDir
import java.io.File
import kotlin.system.exitProcess

/**
 * `android-simulator desktop install|uninstall|list|run`: an APK as an installed desktop app, with
 * a launcher entry in the desktop's own menu, dock or Start menu ([DesktopInstaller]).
 */
internal class DesktopCommand(
  private val args: List<String>,
  private val environment: SimulatorHostEnvironment = SimulatorHostEnvironment.STANDALONE,
  private val installer: DesktopInstaller = DesktopInstaller(),
) {

  fun run() {
    val verb = args.firstOrNull()
    val rest = args.drop(1)
    if (verb == null || verb == "--help" || verb == "-h" || "--help" in rest) {
      println(USAGE)
      return
    }
    when (verb) {
      "install" -> install(rest)
      "uninstall" -> uninstall(rest)
      "list" -> list()
      "run" -> run(rest)
      else -> fail("unknown verb `$verb`: install, uninstall, list or run")
    }
  }

  private fun install(rest: List<String>) {
    // Everything after `--` is for the launcher's `--desktop` launch.
    val split = rest.indexOf("--")
    val own = if (split < 0) rest else rest.take(split)
    val launchArgs = if (split < 0) emptyList() else rest.drop(split + 1)
    val positional =
      positionals(own, VALUE_FLAGS).singleOrNull()
        ?: fail("install takes one APK: android-simulator desktop install <app.apk>")
    val input = File(positional).absoluteFile
    if (!input.exists()) fail("no such APK: $input")
    val apk =
      if (SplitApks.isBundle(input)) {
        val sdk = own.flagValue("--sdk")?.toIntOrNull() ?: SimulatorRuntimeSupport.DEFAULT_SDK
        try {
          SplitApks.ensure(input, composeAiCacheDir("simulator").resolve("merged"), sdk).apk
        } catch (e: SplitApks.Unsupported) {
          fail("cannot merge the split APKs of ${input.name}: ${e.message}")
        }
      } else input
    val info =
      try {
        ApkLauncherInfo.read(apk)
      } catch (e: Exception) {
        fail("cannot read ${apk.name}: ${e.message}")
      }
    val command =
      own.flagValue("--command")?.let { File(it).absoluteFile }
        ?: launcherScript()
        ?: fail(
          "cannot tell where the android-simulator launcher is; pass " +
            "--command <path/to/bin/android-simulator>",
        )
    // Converted once now, so the first launch from the menu starts in seconds; the cache is by
    // content, so the installed copy finds it. First, so a failed conversion installs nothing.
    if ("--no-prepare" !in own && !readyOnApksim(apk, launchArgs)) {
      log("converting ${info.packageName} (once; later launches use the cache)")
      AndroidSimulatorCommand(
          listOf(apk.path, "--prepare") + launchArgs.javaFlag(),
          invokedAs = AndroidSimulatorCommand.NAME,
          environment = environment,
        )
        .run()
    }
    // A watch face's launcher opens it as a desk clock.
    val face = DeskClock.read(apk)
    val record =
      try {
        installer.install(
          apk,
          info,
          DesktopInstaller.InstallOptions(
            command,
            launchArgs,
            own.flagValue("--name"),
            verb = if (face != null) "open" else "--desktop",
          ),
        )
      } catch (e: IllegalStateException) {
        fail(e.message ?: "$e")
      }
    log(
      "installed ${record.label} (${record.packageName})" +
        (if (face != null) ", a watch face, as a desk clock" else "") +
        ": ${record.launcher}",
    )
    log("its data: ${installer.profileOf(record.packageName).dir}")
  }

  /**
   * Whether the launches are apksim's, whose build is then here for the first one. It converts the
   * app itself, in seconds, with the first launch.
   */
  private fun readyOnApksim(apk: File, launchArgs: List<String>): Boolean {
    val launch =
      AgloseDesktop.of(
        listOf(apk.path, "--desktop") + launchArgs,
        hasDisplay = { true },
        fetchLater = { false },
      )
    if (launch !is AgloseDesktop.Launch.Desktop) return false
    if (!System.getenv(AgloseBridge.LAUNCHER_ENV).isNullOrBlank()) return true
    return runCatching { AgloseInstall().launcher() }
      .onFailure { log("no apksim yet: ${it.message}") }
      .isSuccess
  }

  private fun uninstall(rest: List<String>) {
    val pkg =
      positionals(rest, emptySet()).singleOrNull()
        ?: fail("uninstall takes a package: android-simulator desktop uninstall <package>")
    val purge = "--purge" in rest
    val removed = installer.uninstall(pkg, purge) ?: fail("$pkg is not installed")
    log(
      "uninstalled $pkg" +
        if (purge) ", and its data" else "; its data stays in ${installer.profileOf(pkg).dir}",
    )
    if (removed.launcher.isNotEmpty()) log("removed ${removed.launcher}")
  }

  private fun list() {
    val records = installer.list()
    if (records.isEmpty()) {
      log("no apps installed (in ${installer.appsDir()})")
      return
    }
    for (r in records) {
      println(
        listOf(r.packageName, r.label, r.versionName ?: "-", r.launcher).joinToString("\t"),
      )
    }
  }

  private fun run(rest: List<String>) {
    val pkg =
      rest.firstOrNull()?.takeIf { !it.startsWith("-") }
        ?: fail("run takes a package: android-simulator desktop run <package> [options]")
    val record = installer.record(pkg) ?: fail("$pkg is not installed")
    AndroidSimulatorCommand(
        // This run's options, then the install's: a flag's first value is the one taken, so this
        // run's win where they repeat one.
        (if (record.verb == "open") listOf("open", record.apk)
        else listOf("--desktop", record.apk)) + rest.drop(1) + record.launchArgs,
        invokedAs = AndroidSimulatorCommand.NAME,
        environment = environment,
      )
      .run()
  }

  /** A `--java <jdk>` among the launch options, which the conversion uses too. */
  private fun List<String>.javaFlag(): List<String> =
    flagValue("--java")?.let { listOf("--java", it) }.orEmpty()

  private fun log(message: String) = System.err.println("android-simulator desktop: $message")

  private fun fail(message: String): Nothing {
    System.err.println("android-simulator desktop: $message")
    exitProcess(1)
  }

  companion object {
    private val VALUE_FLAGS = setOf("--command", "--name", "--sdk")

    /**
     * The native launcher of an installed (jpackage) build: see `simulator/cli/build.gradle.kts`.
     */
    const val LAUNCHER_PROPERTY = "composeai.cli.launcher"

    internal fun positionals(args: List<String>, valueFlags: Set<String>): List<String> {
      val out = mutableListOf<String>()
      var i = 0
      while (i < args.size) {
        val a = args[i]
        when {
          a in valueFlags -> i++
          a.startsWith("-") -> Unit
          else -> out += a
        }
        i++
      }
      return out
    }

    /**
     * The `android-simulator` launcher this runs from: the native one an installer's launcher names
     * (`composeai.cli.launcher`, set in its JVM options), else the distribution's start script in
     * `bin/` under the install's home (`composeai.cli.appHome`, `$APP_HOME`, or the parent of the
     * `lib/` this class's jar is in).
     */
    fun launcherScript(): File? {
      System.getProperty(LAUNCHER_PROPERTY)
        ?.let { File(it).absoluteFile.normalize() }
        ?.takeIf { it.isFile }
        ?.let {
          return it
        }
      val windows = DesktopOs.of() == DesktopOs.WINDOWS
      val name = if (windows) "android-simulator.bat" else "android-simulator"
      val homes =
        listOfNotNull(
          System.getProperty("composeai.cli.appHome")?.let(::File),
          System.getenv("APP_HOME")?.let(::File),
          runCatching {
            File(DesktopCommand::class.java.protectionDomain.codeSource.location.toURI())
              .parentFile
              ?.parentFile
          }
            .getOrNull(),
        )
      val home = homes.firstOrNull { File(it, "bin/$name").isFile } ?: return null
      return File(stableHome(home), "bin/$name").absoluteFile
    }

    /**
     * `<root>/current` when [home] is the version it points at, as `scripts/install.sh` lays an
     * install out (`<root>/<version>/`, `<root>/current -> <version>`), else [home]. A launcher
     * written into a desktop entry then survives `self-update`, which removes the old version.
     */
    internal fun stableHome(home: File): File {
      val current = File(home.absoluteFile.parentFile ?: return home, "current")
      val same = runCatching { current.canonicalFile == home.canonicalFile }.getOrDefault(false)
      return if (same) current else home
    }

    val USAGE =
      """
      android-simulator desktop install <app.apk> [--name <label>] [--command <launcher>] [--no-prepare] [-- <launch options>]
      android-simulator desktop uninstall <package> [--purge]
      android-simulator desktop list
      android-simulator desktop run <package> [launch options]

      Installs an APK as a desktop app for this user, with no root: it is converted once, its
      label and launcher icon are read from it, and a launcher entry runs it with
      `android-simulator --desktop` (see docs/SIMULATOR.md, "As a desktop app"):

        Linux    ~/.local/share/applications/android-simulator-<package>.desktop, and its icon
                 in ~/.local/share/icons/hicolor/<n>x<n>/apps/
        macOS    ~/Applications/<Label>.app (bundle id ee.schimke.androidsimulator.<package>)
        Windows  Start menu > Android Simulator > <Label> (made with PowerShell)

      The installed APK and the app's data are kept together in its profile directory:
      ~/.local/share/android-simulator/apps/<package> (Linux), ~/Library/Application Support/
      android-simulator/apps/<package> (macOS), %APPDATA%\android-simulator\apps\<package>
      (Windows). Installing again replaces the APK and launcher and keeps the data. Split APKs
      (.apks, .apkm, .xapk) are merged first.

      Options:
        --name <label>        The launcher's name, in place of the APK's label.
        --command <path>      The android-simulator start script the launcher runs (default:
                              the one this runs from).
        --no-prepare          Do not convert the APK or download apksim now; the first launch does.
        -- <options>          Passed to every launch after `--desktop <apk>`, e.g.
                              `-- --links open`.
        --purge               With uninstall: remove the app's data too.
      """
        .trimIndent()
  }
}
