package ee.schimke.composeai.cli.simulator.desktop

import ee.schimke.composeai.cli.simulator.AndroidSimulatorCommand
import ee.schimke.composeai.cli.simulator.DwfRuntimeCommand
import ee.schimke.composeai.cli.simulator.SimulatorHostEnvironment
import ee.schimke.composeai.cli.simulator.SimulatorRuntimeSupport
import ee.schimke.composeai.cli.simulator.SplitApks
import ee.schimke.composeai.cli.simulator.firstSimulatorPositional
import ee.schimke.composeai.cli.simulator.remote.RemoteCommand
import java.awt.Desktop
import java.awt.GraphicsEnvironment
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.math.roundToInt
import kotlin.system.exitProcess

/**
 * `android-simulator open <apk>`: one entry point for a file manager's "Open with" and for a person
 * who does not know what the APK is. A watch face (a Watch Face Format APK, or a watch face
 * service) opens as a desk clock ([DeskClockWindow]); anything else as a desktop app (`--desktop`).
 * Options after the APK go to the launch.
 *
 * It also answers the way each desktop starts a screensaver ([Screensaver]): `/s`, `/p`, `/c` as a
 * Windows `.scr`, and xscreensaver's `-window-id`, `-root` and `$XSCREENSAVER_WINDOW`.
 */
internal class OpenCommand(
  private val args: List<String>,
  private val environment: SimulatorHostEnvironment = SimulatorHostEnvironment.STANDALONE,
  private val env: Map<String, String> = System.getenv(),
  private val launch: (List<String>) -> Unit = { launchArgs ->
    AndroidSimulatorCommand(launchArgs, AndroidSimulatorCommand.NAME, environment).run()
  },
) {

  fun run() {
    if ("--help" in args || "-h" in args) {
      println(USAGE)
      return
    }
    if ("--register" in args) return register()
    if ("--unregister" in args) {
      val removed = FileAssociations().unregister()
      log(if (removed == null) "nothing was registered" else "no longer opens .apk files")
      return
    }
    val scr = env["ANDROID_SIMULATOR_SCR"] == "1"
    val (request, rest) = Screensaver.parse(args, env, scr) ?: (null to args)
    val positional = firstSimulatorPositional(rest.filter { it != "--register" })
    val opened = positional ?: macOpened()
    // An android-simulator:// link, from the web viewer's "Continue on desktop".
    if (opened != null && opened.startsWith("${FileAssociations.SCHEME}://")) {
      return RemoteCommand(listOf("handoff", opened), launchLocal = launch).run()
    }
    val apk =
      opened?.let { File(it).absoluteFile }
        ?: env["ANDROID_SIMULATOR_SCR_APK"]?.let(::File)
        ?: fail("open takes an APK: android-simulator open <app.apk>")
    if (!apk.exists()) fail("no such APK: $apk")
    val face = if (SplitApks.isBundle(apk)) null else DeskClock.read(apk)
    val options = rest.toMutableList().also { it.remove(positional) }
    // A Watch Face Format face runs on Google's Declarative Watch Face runtime or through the WFF
    // compiler sidecar; with neither, the simulator would show its own demo face in its place.
    // The runtime is taken as needed: cached, or else pulled once (and cached) from a Wear OS
    // emulator or watch on adb.
    if (face?.kind == DeskClock.Kind.WFF && "--dwf-runtime" !in options) {
      wffRunnerProblem(
          runtime = runCatching { DwfRuntimeCommand.resolveAuto(allowAdbPull = true) }.getOrNull(),
          compiler = SimulatorRuntimeSupport.locateSidecarJars("lib-rcjvm"),
        )
        ?.let { fail("${apk.name}: $it") }
    }
    // One still per launch: several xscreensaver instances (a monitor each) run at once.
    val still = {
      java.nio.file.Files.createTempFile("android-simulator-xscreensaver-", ".png").toFile().also {
        it.deleteOnExit()
      }
    }
    when (val plan = plan(apk, face, request, options, Screensaver::xWindowSize, still)) {
      is Plan.Launch -> {
        log(plan.what)
        launch(plan.args)
      }
      is Plan.Done -> {
        plan.message?.let { message ->
          if (plan.dialog && !GraphicsEnvironment.isHeadless()) {
            javax.swing.JOptionPane.showMessageDialog(null, message, "Android Simulator", 1)
          } else log(message)
        }
      }
    }
  }

  private fun register() {
    val command =
      args.flagValueOf("--command")?.let { File(it).absoluteFile }
        ?: DesktopCommand.launcherScript()
        ?: fail("cannot tell where the android-simulator launcher is; pass --command <path>")
    val record =
      try {
        FileAssociations().register(command, makeDefault = "--default" in args)
      } catch (e: IllegalStateException) {
        fail(e.message ?: "$e")
      }
    log(
      "opens .apk files from \"Open with\"" +
        (if (record.isDefault) ", and by default" else "") +
        ": " +
        (record.files + record.dirs + record.keys).joinToString(", "),
    )
  }

  /**
   * macOS: the file the Finder opened this bundle with, or the `android-simulator://` link a
   * browser did. It arrives as an Apple Event, not an argument, and only to a JVM that asked for
   * it; this waits a few seconds for one. Null elsewhere, or when none came.
   */
  private fun macOpened(): String? {
    if (DesktopOs.of() != DesktopOs.MAC || GraphicsEnvironment.isHeadless()) return null
    val opened = CompletableFuture<String>()
    return runCatching {
      val desktop = Desktop.getDesktop()
      desktop.setOpenFileHandler { e -> e.files.firstOrNull()?.let { opened.complete(it.path) } }
      if (desktop.isSupported(Desktop.Action.APP_OPEN_URI)) {
        desktop.setOpenURIHandler { e -> opened.complete(e.uri.toString()) }
      }
      opened.get(MAC_OPEN_WAIT_S, TimeUnit.SECONDS)
    }
      .getOrNull()
  }

  private fun List<String>.flagValueOf(flag: String): String? =
    indexOf(flag).takeIf { it >= 0 }?.let { getOrNull(it + 1) }

  private fun log(message: String) = System.err.println("android-simulator open: $message")

  private fun fail(message: String): Nothing {
    System.err.println("android-simulator open: $message")
    exitProcess(1)
  }

  /** What `open` does with an APK. */
  sealed interface Plan {
    data class Launch(val args: List<String>, val what: String) : Plan

    /** Nothing to launch: a screensaver's settings, or its preview. */
    data class Done(val message: String?, val dialog: Boolean = false) : Plan
  }

  companion object {
    private const val MAC_OPEN_WAIT_S = 5L

    /**
     * Why a Watch Face Format face cannot be shown here, or null when it can: with neither
     * [runtime] (`DeclarativeWatchFaceRuntime.apk`) nor the WFF compiler sidecar's [compiler] jars,
     * the simulator has nothing to run it with.
     */
    fun wffRunnerProblem(runtime: File?, compiler: List<File>): String? =
      if (runtime != null || compiler.isNotEmpty()) null
      else
        "a Watch Face Format face, which needs Google's Declarative Watch Face runtime: start " +
          "a Wear OS emulator (or connect a watch) with adb and open it again, and the runtime is " +
          "pulled from it once and cached (`android-simulator dwf-runtime status`); or " +
          "`dwf-runtime install <DeclarativeWatchFaceRuntime.apk>`. (The WFF compiler sidecar, " +
          "lib-rcjvm in compose-preview's distribution, also runs one.) Without either it would " +
          "show the simulator's demo face in its place."

    /** How much of an xscreensaver window the face takes across its shorter side. */
    private const val XSCREENSAVER_FACE = 0.8

    /**
     * What to run for [apk]: its [face] (null for an app), the screensaver [request] it came with,
     * and the [options] after it. [xWindowSize] measures an xscreensaver window, and [stillFile]
     * makes the file its stills go through, one for each launch.
     */
    fun plan(
      apk: File,
      face: DeskClock.Face?,
      request: Screensaver.Request?,
      options: List<String>,
      xWindowSize: (String) -> java.awt.Dimension?,
      stillFile: () -> File = {
        File(System.getProperty("java.io.tmpdir"), "android-simulator-xscreensaver.png")
      },
    ): Plan {
      if (face == null) {
        if (request != null) {
          return Plan.Done(
            "${apk.name} is not a watch face: a screensaver shows one",
            dialog = true,
          )
        }
        return Plan.Launch(listOf("--desktop", apk.path) + options, "${apk.name}: a desktop app")
      }
      val base = DeskClock.launchArgs(apk, face)
      val kind = if (face.kind == DeskClock.Kind.WFF) "Watch Face Format" else "watch face service"
      return when (request) {
        null ->
          Plan.Launch(
            base + "--desk-clock" + options,
            "${apk.name}: a $kind watch face, as a desk clock",
          )
        Screensaver.Request.Show ->
          Plan.Launch(base + "--screensaver" + options, "${apk.name}: the screensaver")
        is Screensaver.Request.Preview ->
          // A preview draws into the Screen Saver Settings dialog's window, which Java cannot.
          Plan.Done(null)
        Screensaver.Request.Configure ->
          Plan.Done(
            "${face.packageName} shows as a watch face, going to ambient after a minute. " +
              "It has no settings here; any key or click closes it.",
            dialog = true,
          )
        is Screensaver.Request.XWindow -> {
          val size = xWindowSize(request.id) ?: java.awt.Dimension(1280, 720)
          val face = (minOf(size.width, size.height) * XSCREENSAVER_FACE).roundToInt()
          val png = stillFile()
          Plan.Launch(
            base +
              listOf(
                "--still",
                png.path,
                "--still-every",
                "1",
                "--still-awake",
                "--still-size",
                "$face",
                "--still-canvas",
                "${size.width}x${size.height}",
                "--still-window",
                request.id,
                "--no-profile",
              ) +
              options,
            "${apk.name}: an xscreensaver hack on window ${request.id}",
          )
        }
      }
    }

    val USAGE =
      """
      android-simulator open <app.apk> [options]
      android-simulator open --register [--default] [--command <launcher>]
      android-simulator open --unregister
      android-simulator open android-simulator://handoff?…

      Opens an APK the way it is meant to be seen: a watch face (a Watch Face Format APK, or a
      watch face service) as a desk clock, a round window with the face alone; anything else as a
      desktop app (--desktop). Options after the APK go to that launch. See docs/SIMULATOR.md,
      "A watch face on the desk".

      --register also makes it the handler of android-simulator:// links, which the simulator's
      web viewer opens to continue a session on this computer (remote handoff).

      Desk clock options:
        --size <s>            small, medium, large, huge, or points across (default medium, 240).
        --ambient-after <s>   Seconds without the pointer over the face before ambient
                              (default 15; 0 for never). Hovering wakes it.
        --no-on-top           A normal window, not always on top.
        --tray                Also a tray / menu-bar icon showing the face.
        --complication <slot>=<choice>
                              What a slot shows, for this launch (repeatable; the right-click
                              menu's Complications chooses and keeps it): weather, battery or
                              sun (the desktop's own data), none, or a data source as
                              <package>/<class>[@<type>] (SHORT_TEXT, RANGED_VALUE, …).
        --style <setting>=<option>
                              The face's style, for this launch (repeatable; the right-click
                              menu's Style chooses and keeps it): an androidx user style setting
                              or a Watch Face Format configuration, by id.
        --flavor <id>         A Watch Face Format flavor (a preset of its configurations).
        --weather <place>     Where the weather is (Open-Meteo: free, no key): a place name or
                              <lat>,<lon>; default, the city of the host's time zone; off for
                              none.
        --screensaver         Full screen, closed by any input (also `/s`, as a Windows .scr).
        --still <png>         No window: write the face to <png> every minute, for a widget.
          --still-every <s>   Every <s> seconds instead (aligned to the clock).
          --still-size <px>   Its size across (default 360).
          --still-ambient     The ambient face (the cheapest); --still-awake keeps it awake.
          --still-square      Keep the watch's black corners instead of a transparent disc.

      Screensavers: `/s`, `/p <hwnd>`, `/c` (a Windows .scr, with ANDROID_SIMULATOR_SCR=1 and
      ANDROID_SIMULATOR_SCR_APK=<face.apk>), and xscreensaver's `-window-id <id>`, `-root` or
      ${'$'}XSCREENSAVER_WINDOW (drawn with ImageMagick's `display -window`).

      --register makes this an "Open with" choice for .apk files for this user (Linux: a .desktop
      entry with the APK MIME type; macOS: ~/Applications/Android Simulator.app; Windows: an
      AndroidSimulator.apk ProgID in OpenWithProgids). --default also makes it the default.
      """
        .trimIndent()
  }
}
