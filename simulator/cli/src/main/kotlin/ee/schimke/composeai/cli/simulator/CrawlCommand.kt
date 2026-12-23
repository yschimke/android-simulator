package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.cli.simulator.aglose.AgloseLaunch
import ee.schimke.composeai.cli.simulator.desktop.DesktopCommand
import ee.schimke.composeai.simulator.testing.Crawler
import ee.schimke.composeai.simulator.testing.Simulator
import java.io.File
import kotlin.system.exitProcess
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * `android-simulator crawl <app.apk> [--out <dir>] [--max-actions <n>] [--max-depth <n>] [launch
 * options]`: explores the app with no test code ([Crawler]) and writes a sitemap of its screens. It
 * launches the app through this same CLI, as `check` does, so every launch option applies.
 */
internal class CrawlCommand(private val args: List<String>) {

  fun run() {
    if ("--help" in args || "-h" in args) {
      println(USAGE)
      return
    }
    val rest = CheckCommand.withoutOptions(args, OWN_OPTIONS)
    val apkArg = apkArgument(rest) ?: fail("crawl takes an APK: ${USAGE.lines().first().trim()}")
    val apk = File(apkArg).absoluteFile
    if (!apk.isFile) fail("no such APK: $apk")
    val out = File(args.flagValue("--out") ?: "build/simulator-crawl").absoluteFile
    val maxActions = count("--max-actions", 150)
    val maxDepth = count("--max-depth", 4)
    // Everything else is a launch option, passed on as given.
    val launch = rest.toMutableList().apply { remove(apkArg) }
    val launcher =
      DesktopCommand.launcherScript()?.path
        ?: fail("cannot find this install's android-simulator launcher to start the app with")
    // With none named, the launch settles it, as any other does (ANDROID_SIMULATOR_BACKEND).
    val backend = args.flagValue("--backend")
    if (backend != null && backend !in BACKENDS)
      fail("--backend is one of ${BACKENDS.joinToString()}, not $backend")
    // On apksim the app runs in `apksim-bridge`, kept alive when Back finishes its last activity
    // so the crawler can `restart` it, in an instance of its own that is removed afterwards.
    val instance =
      if (backend == LaunchTopology.APKSIM)
        ApksimCli.uniqueInstance("crawl-${apk.nameWithoutExtension}")
      else null
    val cli = listOf(launcher) + if (instance != null) listOf("apksim-bridge") else emptyList()
    val launchArgs =
      if (instance != null) {
        runCatching { apksimArgs(launch) }.getOrElse { fail(it.message.orEmpty()) } +
          listOf("--instance", instance)
      } else backendArgs(backend) + launch

    out.mkdirs()
    System.err.println(
      "android-simulator crawl: ${apk.name}${backend?.let { " on $it" }.orEmpty()}, sitemap in $out",
    )
    val graph =
      try {
        Simulator.startCli(
            listOf(apk),
            args = launchArgs,
            cli = cli,
            stderr = File(out, "simulator.log"),
          )
          .use { sim -> Crawler(sim, out, maxActions, maxDepth, log = ::println).run() }
      } finally {
        instance?.let { runCatching { ApksimCli.removeInstance(it) } }
      }
    println(summaryLine(graph["summary"] as JsonObject))
    println("sitemap: ${File(out, "index.html")}")
  }

  private fun count(flag: String, default: Int): Int {
    val value = args.flagValue(flag) ?: return default
    return value.toIntOrNull()?.takeIf { it > 0 }
      ?: fail("$flag takes a number above 0, not $value")
  }

  private fun fail(message: String): Nothing {
    System.err.println("android-simulator crawl: $message")
    exitProcess(2)
  }

  companion object {
    private val BACKENDS =
      listOf(LaunchTopology.ROBOLECTRIC, LaunchTopology.APKSIM, AgloseLaunch.BACKEND)

    internal val OWN_OPTIONS = setOf("--out", "--max-actions", "--max-depth", "--backend")

    /**
     * The APK among the launch arguments. `--transport` is the apksim bridge's own, so the shared
     * positional parser does not know it takes a value.
     */
    internal fun apkArgument(launch: List<String>): String? =
      firstSimulatorPositional(CheckCommand.withoutOptions(launch, setOf("--transport")))

    /**
     * `apksim-bridge`'s arguments for a crawl: a fresh start, kept alive, and the launch options it
     * understands (`--profile`, `--window`, `--transport`); any other is refused, not ignored.
     */
    internal fun apksimArgs(launch: List<String>): List<String> {
      val args = mutableListOf("--fresh", "--keep-alive")
      var i = 0
      while (i < launch.size) {
        when (val flag = launch[i]) {
          "--profile",
          "--transport" -> {
            val value =
              launch.getOrNull(i + 1) ?: throw IllegalArgumentException("$flag takes a value")
            args += listOf(flag, value)
            i++
          }
          "--window" -> args += flag
          else ->
            throw IllegalArgumentException(
              "the apksim backend takes --profile, --window and --transport as launch options, " +
                "not $flag",
            )
        }
        i++
      }
      return args
    }

    /** `--backend` for the launch when the crawl was given one, and nothing when it was not. */
    internal fun backendArgs(backend: String?): List<String> =
      if (backend == null) emptyList() else listOf("--backend", backend)

    /** The crawl in a line: what it found, what it cost. */
    internal fun summaryLine(summary: JsonObject): String {
      fun value(key: String) = (summary[key] as? JsonPrimitive)?.content ?: "0"
      fun seconds(key: String) = "%.1f".format(value(key).toDoubleOrNull() ?: 0.0)
      return "${value("screens")} screens, ${value("edgesToAnotherScreen")} links, " +
        "${value("errors")} errors; ${value("actions")} actions and ${value("restarts")} restarts " +
        "in ${seconds("seconds")} s (${seconds("secondsPerAction")} s an action)"
    }

    val USAGE =
      """
      android-simulator crawl <app.apk> [--out <dir>] [--max-actions <n>] [--max-depth <n>]
                              [--backend robolectric|apksim|aglose]
                              [launch options]

      Explores the app with no test code and writes a sitemap of its screens. From the first screen
      it taps each thing there is to tap and swipes up once, names each screen it reaches by its
      hierarchy (its text and controls, not its pixels), and goes on from the new ones, breadth
      first. To come back to a screen it presses Back, or starts the app afresh and taps its way
      down again.

      Writes to --out (default build/simulator-crawl): index.html (the sitemap: each screen's
      screenshot, how to reach it and where its taps lead), graph.json (screens, edges, timings)
      and a PNG a screen. Prints a line a screen as it finds it.

      --max-actions <n>  taps and swipes to spend, replays included (default 150)
      --max-depth <n>    explore screens up to this many actions from the start (default 4)
      --backend <b>      robolectric (default, or ANDROID_SIMULATOR_BACKEND), or apksim: the Android CLI's experimental
                         `android apksim` (the real framework), through `apksim-bridge
                         --keep-alive`, in a fresh instance removed afterwards; or aglose:
                         aglose's apksim, also experimental

      Launch options (--state, --form-factor, --browser, …) apply to the app's launch. On apksim
      only --profile (phone, tablet, wear, tv, auto, …), --window and --transport apply.
      """
        .trimIndent()
  }
}
