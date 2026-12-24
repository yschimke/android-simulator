package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.LaunchTopology
import ee.schimke.composeai.cli.simulator.flagValuesAll
import java.io.File

/**
 * An ordinary `android-simulator <apk>` launch run on aglose's apksim instead: `--backend aglose`
 * for one launch, [ENV] for all of them. [of] turns the launch's options into [AgloseBridge]'s.
 *
 * Asked for by the flag, an option apksim has no answer to is refused by name. With [ENV] such a
 * launch stays in this simulator and says why, so the variable can be left set.
 */
internal sealed interface AgloseLaunch {
  /** This simulator runs it, as ever; [note] says why, when [ENV] asked for apksim. */
  data class Simulator(val note: String? = null) : AgloseLaunch

  /** [AgloseBridge] runs, with [bridgeArgs]. */
  data class Aglose(val bridgeArgs: List<String>) : AgloseLaunch

  data class Refused(val message: String) : AgloseLaunch

  private class Unsupported(message: String) : Exception(message)

  companion object {
    /** The backend of launches that name none: [BACKEND], or `robolectric`. */
    const val ENV = "ANDROID_SIMULATOR_BACKEND"
    const val BACKEND = "aglose"
    private const val FLAG = "--backend"

    fun of(
      args: List<String>,
      env: (String) -> String? = System::getenv,
      unavailable: () -> String? = {
        if (env(AgloseBridge.LAUNCHER_ENV).isNullOrBlank()) AgloseInstall().unavailable() else null
      },
      formFactorOf: (File) -> ApkFormFactor = { ApkFormFactor.detect(it) },
      // The build that AgloseInstall downloads has no watch's screens yet.
      watchScreens: () -> Boolean = {
        env(AgloseBridge.LAUNCHER_ENV)
          ?.ifBlank { null }
          ?.let { AgloseBridge.takes(File(it), "--launcher") } ?: false
      },
    ): AgloseLaunch {
      // `<device>=<backend>` is one device's of a launch with several (LaunchTopology).
      val named = args.flagValuesAll(FLAG).filter { '=' !in it }
      val fromEnv = env(ENV)?.trim()?.ifEmpty { null }
      val backend = named.lastOrNull() ?: fromEnv ?: LaunchTopology.ROBOLECTRIC
      if (backend != BACKEND && backend != LaunchTopology.ROBOLECTRIC) {
        val source = if (named.isEmpty()) ENV else FLAG
        return Refused(
          "$source: unknown backend $backend (${LaunchTopology.ROBOLECTRIC} or $BACKEND" +
            (if (named.isEmpty()) ")" else ", or <device>=${LaunchTopology.APKSIM})"),
        )
      }
      if (backend == LaunchTopology.ROBOLECTRIC) return Simulator()
      return try {
        val bridgeArgs = bridgeArgs(args, formFactorOf, watchScreens)
        unavailable()?.let { throw Unsupported(it) }
        Aglose(bridgeArgs)
      } catch (e: Unsupported) {
        if (named.isNotEmpty()) Refused("$FLAG $BACKEND: ${e.message}")
        else Simulator("$ENV=$BACKEND, but this launch stays in the simulator: ${e.message}")
      }
    }

    private fun bridgeArgs(
      args: List<String>,
      formFactorOf: (File) -> ApkFormFactor,
      watchScreens: () -> Boolean,
    ): List<String> {
      var apk: File? = null
      var control = false
      var window: Boolean? = null
      var form: ApkFormFactor? = null
      var display = Display()
      var fontScale: String? = null
      var launcher = false
      var oneProcess = false
      var i = 0
      while (i < args.size) {
        val arg = args[i++]
        val flag = arg.substringBefore('=')
        val value = {
          if ('=' in arg) arg.substringAfter('=')
          else args.getOrNull(i++) ?: throw Unsupported("$flag requires a value")
        }
        when (flag) {
          FLAG ->
            value().let { if ('=' in it) throw Unsupported("apksim runs one device, not $it") }
          "--control" ->
            value().let {
              if (it != "stdio") throw Unsupported("apksim takes no --control $it, only stdio")
              control = true
            }
          "--window" -> window = true
          "--headless" -> window = false
          "--form-factor" ->
            value().let { id ->
              form =
                ApkFormFactor.entries.find { it.id == id }
                  ?: throw Unsupported("unknown --form-factor $id")
            }
          "--qualifiers" -> display = display(value())
          "--font-scale" -> fontScale = value()
          "--launcher" -> launcher = true
          "--one-process" -> oneProcess = true
          // The one level apksim has.
          "--sdk" ->
            value().let { if (it != "$SDK") throw Unsupported("apksim runs API $SDK, not $it") }
          // What it does anyway: no bubblewrap, and nothing drawn for the agent's input.
          "--no-sandbox",
          "--hide-agent",
          "--verbose",
          "-v" -> {}
          else -> {
            if (arg.startsWith("-")) throw Unsupported("apksim has no $flag")
            if (apk != null) throw Unsupported("apksim runs one APK: $apk or $arg")
            apk = File(arg)
          }
        }
      }
      val file = apk ?: throw Unsupported("it needs an APK")
      if (file.extension.lowercase() !in PACKAGES) throw Unsupported("$file is not an APK")
      val shape = form ?: runCatching { formFactorOf(file) }.getOrNull()
      val device = device(shape, display.size)
      if (launcher && shape != ApkFormFactor.WEAR) {
        throw Unsupported("apksim has --launcher only on a watch")
      }
      if (launcher && !watchScreens()) {
        throw Unsupported(
          "this apksim build has no --launcher; name one with ${AgloseBridge.LAUNCHER_ENV}",
        )
      }
      return buildList {
        add(file.path)
        // A launch starts with no data, as the simulator's does; a `restart` keeps it.
        add("--fresh")
        device?.let { addAll(listOf("--device", it)) }
        display.locale?.let { addAll(listOf("--locale", it)) }
        display.appearance?.let { addAll(listOf("--appearance", it)) }
        fontScale?.let { addAll(listOf("--font-scale", it)) }
        if (launcher) add("--launcher")
        if (oneProcess) addAll(listOf(AgloseBridge.PROCESSES, "one"))
        // As the simulator: a control channel gets no window unless asked for one.
        if (window ?: !control) add("--window")
        // Its last activity finished, or a crash: a client can `restart` it, as in the simulator.
        add(if (control) "--keep-alive" else "--no-control")
      }
    }

    /** apksim's `--device`: the display asked for, else the form factor's; null for its phone. */
    private fun device(form: ApkFormFactor?, size: String?): String? =
      when (form) {
        null,
        ApkFormFactor.PHONE -> size
        ApkFormFactor.WEAR ->
          if (size == null) "wear" else throw Unsupported("a watch takes no display size on apksim")
        ApkFormFactor.TV -> size ?: "tv"
        else -> throw Unsupported("apksim has no ${form.id} device")
      }

    private class Display(
      val size: String? = null,
      val locale: String? = null,
      val appearance: String? = null,
    )

    private val WIDTH = Regex("w(\\d+)dp")
    private val HEIGHT = Regex("h(\\d+)dp")
    private val DENSITY = Regex("(\\d+)dpi")
    private val LOCALE = Regex("([a-z]{2,3})(?:-r([A-Z]{2}))?")
    private val DENSITIES =
      mapOf("mdpi" to 1.0, "hdpi" to 1.5, "xhdpi" to 2.0, "xxhdpi" to 3.0, "xxxhdpi" to 4.0)

    /** Android's resource [qualifiers], those apksim can be started with. */
    private fun display(qualifiers: String): Display {
      var width: Int? = null
      var height: Int? = null
      var density: Double? = null
      var locale: String? = null
      var appearance: String? = null
      var portrait: Boolean? = null
      // A language's region is a token of its own: `en-rGB`.
      for (token in qualifiers.trimStart('+').split(Regex("-(?!r[A-Z]{2}\\b)"))) {
        when {
          token.isEmpty() -> {}
          WIDTH.matches(token) -> width = WIDTH.matchEntire(token)!!.groupValues[1].toInt()
          HEIGHT.matches(token) -> height = HEIGHT.matchEntire(token)!!.groupValues[1].toInt()
          token in DENSITIES -> density = DENSITIES[token]
          DENSITY.matches(token) ->
            density = DENSITY.matchEntire(token)!!.groupValues[1].toInt() / 160.0
          token == "night" -> appearance = "dark"
          token == "notnight" -> appearance = "light"
          token == "port" -> portrait = true
          token == "land" -> portrait = false
          LOCALE.matches(token) -> locale = token.replace("-r", "-")
          else -> throw Unsupported("apksim starts with no `$token` in --qualifiers")
        }
      }
      val sized = width != null || height != null || density != null || portrait != null
      val (w, h) = (width ?: 0) to (height ?: 0)
      if (sized && (w == 0 || h == 0)) {
        throw Unsupported("apksim takes a display's width and height together in --qualifiers")
      }
      if (portrait != null && portrait != (h >= w)) {
        throw Unsupported("--qualifiers $qualifiers: ${w}x$h is the other orientation")
      }
      val size = if (sized) "${w}x$h@${density ?: 1.0}" else null
      return Display(size, locale, appearance)
    }

    /** One APK, or a set of splits. */
    private val PACKAGES = setOf("apk", "apks", "xapk", "apkm")

    private const val SDK = 37
  }
}
