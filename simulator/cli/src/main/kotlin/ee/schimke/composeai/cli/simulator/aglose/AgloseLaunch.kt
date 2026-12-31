package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.DwfRuntimeCommand
import ee.schimke.composeai.cli.simulator.LAUNCH_VALUE_FLAGS
import ee.schimke.composeai.cli.simulator.LaunchTopology
import ee.schimke.composeai.cli.simulator.ManifestSignals
import ee.schimke.composeai.cli.simulator.NamedSnapshots
import ee.schimke.composeai.cli.simulator.device.Jdwp
import ee.schimke.composeai.cli.simulator.flagValuesAll
import java.io.File
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonObject

/**
 * An ordinary `android-simulator <apk>` launch run on aglose's apksim: what a launch gets that
 * names no backend on Linux or a Mac with an apksim build for the machine. [of] turns the launch's
 * options into [AgloseBridge]'s.
 *
 * Asked for by the flag, an option apksim has no answer to is refused by name. Any other such
 * launch, [ENV]'s included, runs in the Robolectric simulator and says why.
 */
internal sealed interface AgloseLaunch {
  /** The Robolectric simulator runs it; [note] says why, when it could have been apksim. */
  data class Simulator(val note: String? = null) : AgloseLaunch

  /** [AgloseBridge] runs, with [bridgeArgs]. */
  data class Aglose(val bridgeArgs: List<String>) : AgloseLaunch

  /** [AglosePair] runs a phone and its watch, each as [Aglose] does one app. */
  data class Paired(val phone: List<String>, val watch: List<String>) : AgloseLaunch

  data class Refused(val message: String) : AgloseLaunch

  /** What a launch takes from the APK's manifest beside its form factor. */
  data class Traits(
    /** `package/class` of the activity for AI glasses' display. */
    val projectedActivity: String? = null,
    /** It has a Car App Library service, for a car's host to show. */
    val carApp: Boolean = false,
    /** It has an activity that a launcher starts, or is a home app. */
    val starts: Boolean = true,
    /** It has a tile, which a watch's own screens show. */
    val tiles: Boolean = false,
  )

  private open class Unsupported(message: String) : Exception(message)

  /** A device with no app on it, which is no launch of apksim's to begin with. */
  private class NoApp : Unsupported("it needs an APK")

  /** `--project` made no APK. */
  class NotBuilt(message: String) : Exception(message)

  companion object {
    /** The backend of launches that name none, [BACKEND] or `robolectric`, in place of ours. */
    const val ENV = "ANDROID_SIMULATOR_BACKEND"
    const val BACKEND = "aglose"
    private const val FLAG = "--backend"

    /** The watch's APK, for a phone and a watch that are paired. */
    private const val PAIR = "--pair"

    /** Options of a `--pair` launch that are its watch's alone. */
    private val WATCHES = setOf("--watchface", "--dwf-runtime", AgloseBridge.WEAR_RENDERERS)

    /** Those that both devices take. The rest are the phone's, as in the simulator. */
    private val SHARED =
      setOf("--control", "--headless", "--window", "--launcher", "--state", "--font-scale") +
        setOf("--location", "--anr-timeout", "--one-process", "--permissions", "--sdk") +
        setOf(AgloseAudio.FLAG, AgloseBridge.RELAUNCH, AgloseBridge.SCREEN_READER) +
        setOf(AgloseBridge.STRICT, AgloseLeaks.DETECT, AgloseBridge.NO_INSPECT) +
        setOf(AgloseBridge.INSPECT, AgloseFindings.ENABLE, AgloseFindings.IGNORE) +
        setOf(AgloseFirebase.LIVE, AgloseFirebase.EMULATOR, AgloseBridge.REPLAY)

    /** Those that apksim has for one app only. */
    private val ALONE =
      setOf("--scenario", "--from-snapshot", AgloseReload.PROJECT, AgloseReload.LIVE) +
        // `"device":"phone/<package>"` names an app of the simulator's pairs.
        setOf("--install", "--apps") +
        setOf(AgloseBridge.PEER, AglosePrivacy.FLAG)

    /** A desktop app's launch is [AgloseDesktop]'s; one that it left alone is not for apksim. */
    private const val DESKTOP = "--desktop"

    /** Whether a launch that names no backend is apksim's here, given a build for the machine. */
    fun isDefault(os: String = System.getProperty("os.name")): Boolean =
      os.equals("Linux", true) || os.startsWith("Mac")

    fun of(
      args: List<String>,
      env: (String) -> String? = System::getenv,
      unavailable: () -> String? = {
        if (env(AgloseBridge.LAUNCHER_ENV).isNullOrBlank()) AgloseInstall().unavailable() else null
      },
      formFactorOf: (File) -> ApkFormFactor = { ApkFormFactor.detect(it) },
      isFormatFace: (File) -> Boolean = { it.isFile && ApkFormFactor.inspect(it).isWffWatchFace },
      faceRuntime: () -> File? = { DwfRuntimeCommand.resolveAuto(allowAdbPull = false) },
      watchScreens: () -> Boolean = { takes(env, "--launcher") },
      homeScreen: () -> Boolean = { able(env, AgloseBridge::hasHomeScreen) },
      // `--dwf-runtime` went when the faces came: before, a face was bound and not drawn.
      watchFaces: () -> Boolean = {
        able(env) {
          AgloseBridge.takes(it, "--watchface") && !AgloseBridge.takes(it, "--dwf-runtime")
        }
      },
      traitsOf: (File) -> Traits = ::traits,
      // The builds that have it also have the headset, the glasses' own screen and a car's host.
      glasses: () -> Boolean = { takes(env, AgloseBridge.GLASSES) },
      stopsClock: () -> Boolean = { able(env, AgloseClock::stops) },
      cutouts: () -> Boolean = { takes(env, "--cutout") },
      // StrictMode and the leak detector are our plugin's.
      plugins: () -> Boolean = { takes(env, AgloseBridge.PLUGIN_OPTION) },
      snapshot: (name: String, apk: File) -> File = { name, apk ->
        NamedSnapshots.resolve(name, ApkFormFactor.packageOf(apk))
      },
      startsFromData: () -> Boolean = { takes(env, AgloseSnapshots.FROM) },
      severalApps: () -> Boolean = { able(env, AgloseBridge::takesSeveral) },
      pairs: () -> Boolean = {
        able(env) { AgloseGoogle.available(it) && AgloseBridge.takes(it, AgloseGoogle.WEARABLE) }
      },
      build: (List<String>) -> File = ::built,
      /** Has the build here, downloaded if need be; why not, when that fails. */
      install: () -> String? = { install(env) },
      /** Why its scenario cannot run on apksim, for a launch that did not ask for it by name. */
      scenario: () -> String? = { null },
      byDefault: () -> Boolean = { isDefault() },
    ): AgloseLaunch {
      // `<device>=<backend>` is one device's of a launch with several (LaunchTopology).
      val named = args.flagValuesAll(FLAG).filter { '=' !in it }
      val fromEnv = env(ENV)?.trim()?.ifEmpty { null }
      val backend =
        named.lastOrNull()
          ?: fromEnv
          ?: if (byDefault() && DESKTOP !in args && unavailable() == null) BACKEND
          else LaunchTopology.ROBOLECTRIC
      if (backend != BACKEND && backend != LaunchTopology.ROBOLECTRIC) {
        val source = if (named.isEmpty()) ENV else FLAG
        return Refused(
          "$source: unknown backend $backend (${LaunchTopology.ROBOLECTRIC} or $BACKEND" +
            (if (named.isEmpty()) ")" else ", or <device>=${LaunchTopology.APKSIM})"),
        )
      }
      if (backend == LaunchTopology.ROBOLECTRIC) {
        val ours =
          listOf(AgloseBridge.RELAUNCH, AgloseBridge.PEER).firstOrNull { it in args }
            ?: AgloseBridge.PROP.takeIf { args.flagValuesAll(it).isNotEmpty() }
            ?: return Simulator()
        return Refused("$ours is only for $FLAG $BACKEND")
      }
      return try {
        val bridgeArgsOf = { of: List<String> ->
          bridgeArgs(
            of,
            formFactorOf,
            isFormatFace,
            faceRuntime,
            watchScreens,
            homeScreen,
            watchFaces,
            traitsOf,
            glasses,
            stopsClock,
            cutouts,
            plugins,
            snapshot,
            startsFromData,
            severalApps,
            // Not a build first, to say afterwards that apksim does not run here.
            build = {
              unavailable()?.let { why -> throw Unsupported(why) }
              build(it)
            },
          )
        }
        val launch =
          if (PAIR in args) {
            val (phone, watch) = paired(args)
            if (!pairs())
              throw Unsupported("this apksim build has no Wearable Data Layer for $PAIR")
            Paired(bridgeArgsOf(phone), bridgeArgsOf(watch))
          } else Aglose(bridgeArgsOf(args))
        unavailable()?.let { throw Unsupported(it) }
        if (named.isEmpty()) {
          scenario()?.let { throw Unsupported(it) }
          install()?.let { throw Unsupported(it) }
        }
        launch
      } catch (e: NotBuilt) {
        // Nor would the simulator have an APK to run.
        Refused(e.message!!)
      } catch (e: Unsupported) {
        // Robolectric would leave a property out, and the app would see another device than asked
        // for.
        val onlyHere =
          AgloseBridge.RELAUNCH in args || args.flagValuesAll(AgloseBridge.PROP).isNotEmpty()
        if (named.isNotEmpty() || onlyHere) {
          Refused("$FLAG $BACKEND: ${e.message}")
        } else if (e is NoApp && fromEnv == null) Simulator()
        else Simulator("runs on Robolectric, not apksim: ${e.message}")
      }
    }

    /**
     * The options of a `--pair` launch as each device's own: the phone's are the launch's, and the
     * watch takes those of [SHARED] with it.
     */
    private fun paired(args: List<String>): Pair<List<String>, List<String>> {
      val phone = mutableListOf<String>()
      val watch = mutableListOf<String>()
      var i = 0
      while (i < args.size) {
        val arg = args[i++]
        val flag = arg.substringBefore('=')
        if (flag in ALONE) throw Unsupported("apksim has no $flag with $PAIR")
        val option =
          if (arg in LAUNCH_VALUE_FLAGS) listOfNotNull(arg, args.getOrNull(i++)) else listOf(arg)
        val value = if ('=' in arg) arg.substringAfter('=') else option.last()
        when {
          flag == PAIR -> watch += value
          flag == "$PAIR-qualifiers" -> watch += listOf("--qualifiers", value)
          flag in WATCHES -> watch += option
          // A watch is on its phone's network over Bluetooth, which apksim has as Wi-Fi.
          flag == "--network" -> {
            phone += option
            watch += listOf(flag, if (value == "offline") value else "wifi")
          }
          else -> {
            phone += option
            if (flag in SHARED) watch += option
          }
        }
      }
      return phone to watch + listOf("--form-factor", ApkFormFactor.WEAR.id)
    }

    fun install(env: (String) -> String?): String? =
      if (env(AgloseBridge.LAUNCHER_ENV).isNullOrBlank()) {
        runCatching { AgloseInstall().launcher() }.exceptionOrNull()?.let { it.message ?: "$it" }
      } else null

    /**
     * Whether the build that a person names can do something. The one that [AgloseInstall]
     * downloads, perhaps only after this, can do all that is asked here.
     */
    private fun able(env: (String) -> String?, asked: (File) -> Boolean): Boolean =
      env(AgloseBridge.LAUNCHER_ENV)?.ifBlank { null }?.let { asked(File(it)) } ?: true

    private fun takes(env: (String) -> String?, option: String): Boolean =
      able(env) { AgloseBridge.takes(it, option) }

    private fun bridgeArgs(
      args: List<String>,
      formFactorOf: (File) -> ApkFormFactor,
      isFormatFace: (File) -> Boolean,
      faceRuntime: () -> File?,
      watchScreens: () -> Boolean,
      homeScreen: () -> Boolean,
      watchFaces: () -> Boolean,
      traitsOf: (File) -> Traits,
      glasses: () -> Boolean,
      stopsClock: () -> Boolean,
      cutouts: () -> Boolean,
      plugins: () -> Boolean,
      snapshot: (String, File) -> File,
      startsFromData: () -> Boolean,
      severalApps: () -> Boolean,
      build: (List<String>) -> File,
    ): List<String> {
      val project = mutableListOf<String>()
      var live = false
      val beside = mutableListOf<File>()
      var directory: File? = null
      var apk: File? = null
      var control = false
      var window: Boolean? = null
      var form: ApkFormFactor? = null
      var display = Display()
      var preset: List<String>? = null
      var pixels: String? = null
      var debug = false
      var debugPort: String? = null
      val passed = mutableListOf<String>()
      val states = mutableListOf<File>()
      var reader = false
      var fontScale: String? = null
      var launcher = false
      var face: String? = null
      var runtime: String? = null
      var renderers = false
      var oneProcess = false
      var relaunch = false
      var from: String? = null
      val network = mutableListOf<String>()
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
          // Its runner talks to the bridge as a client does.
          "--scenario" -> {
            value()
            control = true
          }
          in AgloseScenario.RUNNER_VALUES -> value()
          in AgloseScenario.RUNNER_FLAGS -> {}
          "--browser" ->
            value().let {
              if (it != "none") throw Unsupported("apksim takes no $flag $it, only none")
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
          "--device" ->
            value().let {
              preset = PRESETS[it.lowercase()] ?: throw Unsupported("apksim has no --device $it")
            }
          "--screen-size" ->
            value().let {
              if (!PIXELS.matches(it)) throw Unsupported("--screen-size takes pixels, not $it")
              pixels = it
            }
          "--location" ->
            value().filterNot(Char::isWhitespace).let {
              if (!PLACE.matches(it)) {
                throw Unsupported("apksim's --location takes `lat,lng`, not $it")
              }
              passed += listOf(flag, it)
            }
          "--anr-timeout" ->
            value().let {
              if (it.toIntOrNull() !in 0..3600) {
                throw Unsupported("apksim's --anr-timeout takes 0 to 3600 whole seconds, not $it")
              }
              passed += listOf(flag, it)
            }
          "--fingerprint" -> passed += listOf(AgloseBridge.BUILD, "FINGERPRINT=${value()}")
          "--model" -> passed += listOf(AgloseBridge.BUILD, "MODEL=${value()}")
          AgloseBridge.PROP ->
            value().let {
              if (!PROPERTY.matches(it)) throw Unsupported("$flag takes NAME=VALUE, not $it")
              passed += listOf(flag, it)
            }
          "--debug" -> debug = true
          AgloseAudio.FLAG ->
            value().let {
              if (it !in AgloseAudio.MODES) throw Unsupported("$flag has no $it")
              passed += listOf(flag, it)
            }
          AgloseAudio.RECORD -> passed += listOf(flag, File(value()).absolutePath)
          "--cutout" -> {
            if (!cutouts()) {
              throw Unsupported(
                "this apksim build has no --cutout; name one with ${AgloseBridge.LAUNCHER_ENV}",
              )
            }
            passed +=
              value().let {
                listOf(
                  "--cutout",
                  AgloseDevice.CUTOUTS[it] ?: throw Unsupported("--cutout has no $it"),
                )
              }
          }
          "--debug-port" ->
            value().let {
              if (it.toIntOrNull() !in 1..65535) throw Unsupported("--debug-port takes a port")
              debugPort = it
            }
          "--font-scale" -> fontScale = value()
          "--state" -> states += File(value())
          AgloseBridge.SCREEN_READER -> reader = true
          "--launcher" -> launcher = true
          "--watchface" -> face = value()
          "--dwf-runtime" -> runtime = value()
          "--one-process" -> oneProcess = true
          AgloseBridge.RELAUNCH -> relaunch = true
          "--from-snapshot" -> from = value()
          AgloseBridge.PEER ->
            value().let {
              if (!PEER.matches(it)) throw Unsupported("$flag takes listen:PATH or connect:PATH")
              passed += listOf(flag, it)
            }
          AgloseReload.PROJECT,
          in AgloseReload.OPTIONS -> project += listOf(flag, value())
          AgloseReload.LIVE -> live = true
          AgloseFindings.ENABLE,
          AgloseFindings.IGNORE -> passed += listOf(flag, value())
          AgloseBridge.STRICT,
          AgloseBridge.WEAR_RENDERERS,
          AglosePrivacy.FLAG,
          AgloseLeaks.DETECT -> {
            if (!plugins()) {
              throw Unsupported(
                "this apksim build has no $flag; name one with ${AgloseBridge.LAUNCHER_ENV}",
              )
            }
            passed += flag
            if (flag == AgloseBridge.WEAR_RENDERERS) renderers = true
          }
          "--install" -> beside += File(value())
          "--apps" -> directory = File(value())
          AgloseBridge.INSPECT,
          AgloseBridge.NO_INSPECT -> network += flag
          AgloseFirebase.LIVE -> passed += flag
          AgloseFirebase.EMULATOR ->
            value().let {
              if (it !in AgloseFirebase.EMULATORS) {
                throw Unsupported(
                  "apksim takes only $flag ${AgloseFirebase.EMULATORS.joinToString(" or ")}, not $it",
                )
              }
              passed += listOf(flag, it)
            }
          AgloseBridge.REPLAY -> network += listOf(flag, value())
          "--network-replay-miss" ->
            value().let {
              if (it != "fail") throw Unsupported("apksim takes no $flag $it, only fail")
            }
          "--network" ->
            network +=
              when (val kind = value()) {
                "wifi" -> emptyList()
                "cellular" -> listOf("--wifi", "off", "--cellular", "on")
                "offline" -> listOf("--wifi", "off")
                else -> throw Unsupported("apksim starts on no $kind network")
              }
          // The one level apksim has.
          "--sdk" ->
            value().let { if (it != "$SDK") throw Unsupported("apksim runs API $SDK, not $it") }
          // What it does anyway: no bubblewrap, nothing drawn for the agent's input, no second
          // app kept ready for a restart, and every reload compiled by Gradle.
          "--no-sandbox",
          "--hide-agent",
          "--no-standby",
          "--no-warm-compile",
          "--verbose",
          "-v" -> {}
          else -> {
            if (arg.startsWith("-")) throw Unsupported("apksim has no $flag")
            if (apk != null) throw Unsupported("apksim runs one APK: $apk or $arg")
            apk = File(arg)
          }
        }
      }
      // A face in the Watch Face Format has no code: what runs is Google's runtime, showing it, or
      // our
      // plugin beside the face's own package.
      val formatFace =
        face?.let(::File)?.takeIf { it.extension.lowercase() == "apk" }
          // With a name too: it can only be this one face's.
          ?: apk?.takeIf(isFormatFace)
      val builtin = formatFace != null && runtime?.lowercase() == "builtin"
      if (formatFace != null) {
        if (apk != null && apk != formatFace) {
          throw Unsupported("apksim runs one app, and a face in the Watch Face Format is that")
        }
        face = formatFace.absolutePath
        if (builtin && !plugins()) {
          throw Unsupported(
            "this apksim build has no --dwf-runtime $runtime; name one with " +
              AgloseBridge.LAUNCHER_ENV,
          )
        }
        apk = if (builtin) formatFace.absoluteFile else runtime(runtime, faceRuntime)
        form = ApkFormFactor.WEAR
      } else if (runtime != null) {
        throw Unsupported("--dwf-runtime is for a face in the Watch Face Format")
      }
      if (AgloseReload.PROJECT !in project && (live || project.isNotEmpty())) {
        throw Unsupported("${project.firstOrNull() ?: AgloseReload.LIVE} needs --project <dir>")
      }
      val file = apk ?: if (project.isEmpty()) throw NoApp() else build(project)
      if (file.extension.lowercase() !in PACKAGES) throw Unsupported("$file is not an APK")
      directory?.let { dir ->
        val here = file.absoluteFile
        beside +=
          dir
            .listFiles { f -> f.isFile && f.extension.lowercase() == "apk" }
            ?.filter { it.absoluteFile != here }
            ?.sortedBy { it.name }
            ?: throw Unsupported("--apps takes a directory of APKs; $dir is not one")
      }
      if (beside.isNotEmpty()) {
        beside
          .firstOrNull { it.extension.lowercase() !in PACKAGES || !it.isFile }
          ?.let { throw Unsupported("$it is not an APK") }
        if (!severalApps()) {
          throw Unsupported(
            "this apksim build runs one app without its window; name one with ${AgloseBridge.LAUNCHER_ENV}",
          )
        }
        // Each is one app's, and every app on the device is started with the same options.
        val alone =
          mapOf(
            "--from-snapshot" to (from != null),
            "--debug" to (debug || debugPort != null),
            "--watchface" to (face != null),
            "--launcher" to launcher,
          )
        alone.entries
          .firstOrNull { it.value }
          ?.let { throw Unsupported("apksim takes no ${it.key} with several apps on the device") }
      }
      val shape = form ?: runCatching { formFactorOf(file) }.getOrNull()
      if (shape in SURFACES && !glasses()) {
        throw Unsupported(
          "this apksim build has no ${shape!!.id} device; name one with ${AgloseBridge.LAUNCHER_ENV}",
        )
      }
      if (beside.isNotEmpty() && (shape == ApkFormFactor.GLIMMER || shape == ApkFormFactor.CAR)) {
        throw Unsupported("apksim runs one app on a ${shape.id} device")
      }
      val traits = traitsOf(file)
      // An app of tiles alone is found beside the watch face. One of complications alone is not:
      // the
      // simulator puts them on its face, apksim on none.
      val nothingToStart =
        !traits.starts &&
          face == null &&
          traits.projectedActivity == null &&
          !(shape == ApkFormFactor.CAR && traits.carApp)
      if (nothingToStart) {
        if (!traits.tiles || !watchScreens() || beside.isNotEmpty()) {
          throw Unsupported("the app has no activity to start")
        }
        launcher = true
      }
      if (display.watch && shape != ApkFormFactor.WEAR) {
        throw Unsupported("apksim takes `round` and `watch` in --qualifiers only for a watch's app")
      }
      // The form factor's own density, as in the simulator.
      val dpi = display.dpi ?: if (shape in KINDS) 320 else 240
      val size = if (pixels == null) display.size else "${pixels}px@${dpi}dpi"
      if (size == null && display.dpi != null) throw Unsupported(TOGETHER)
      if (preset != null) {
        if (size != null) throw Unsupported("--device sets the display; drop the other size")
        if (shape != null && shape != ApkFormFactor.PHONE) {
          throw Unsupported("--device is for a phone's app, not a ${shape.id}'s")
        }
      }
      val screen =
        preset
          ?: (device(shape, size)?.let { listOf("--device", it) }.orEmpty() +
            // A size alone is a phone's or a tablet's.
            KINDS[shape]?.takeIf { size != null }?.let { listOf(AgloseBridge.KIND, it) }.orEmpty())
      if (
        launcher && shape != null && shape != ApkFormFactor.WEAR && shape != ApkFormFactor.PHONE
      ) {
        throw Unsupported("apksim has --launcher only on a phone and a watch")
      }
      if (launcher && shape != ApkFormFactor.WEAR && !homeScreen()) {
        throw Unsupported(
          "this apksim build has no home screen on a phone; name one with ${AgloseBridge.LAUNCHER_ENV}",
        )
      }
      if (renderers && shape != ApkFormFactor.WEAR) {
        throw Unsupported("apksim has ${AgloseBridge.WEAR_RENDERERS} only on a watch")
      }
      if (launcher && !watchScreens()) {
        throw Unsupported(
          "this apksim build has no --launcher; name one with ${AgloseBridge.LAUNCHER_ENV}",
        )
      }
      if (face != null && shape != ApkFormFactor.WEAR) {
        throw Unsupported("apksim has --watchface only on a watch")
      }
      if (face != null && !watchFaces()) {
        throw Unsupported(
          "this apksim build shows no watch faces; name one with ${AgloseBridge.LAUNCHER_ENV}",
        )
      }
      val data = from?.let { saved(it, file, snapshot, startsFromData) }
      return buildList {
        add(file.path)
        beside.forEach { addAll(listOf(AgloseBridge.BESIDE, it.path)) }
        // A launch starts with no data, as the simulator's does; a `restart` keeps it.
        add("--fresh")
        data?.let { addAll(listOf(AgloseSnapshots.FROM, it.path)) }
        addAll(screen)
        display.locale?.let { addAll(listOf("--locale", it)) }
        display.appearance?.let { addAll(listOf("--appearance", it)) }
        fontScale?.let { addAll(listOf("--font-scale", it)) }
        if (launcher) add("--launcher")
        if (nothingToStart) add(AgloseBridge.NO_ACTIVITY)
        face?.let { addAll(listOf("--watchface", it)) }
        if (builtin) add(AgloseBridge.FACE_PLAYER)
        addAll(network)
        addAll(passed)
        val shaped = shape ?: ApkFormFactor.PHONE
        addAll(
          state(states, if (shaped == ApkFormFactor.WEAR) "watch" else shaped.id, stopsClock),
        )
        if (reader) add(AgloseBridge.SCREEN_READER)
        if (debug || debugPort != null) {
          addAll(listOf("--debug", debugPort ?: "${Jdwp.freePort()}"))
        }
        // As the simulator: the glasses' activity on their own screen, or the phone's half with
        // glasses connected to project onto.
        if (traits.projectedActivity != null) {
          if (shape == ApkFormFactor.GLIMMER) {
            addAll(listOf("--activity", traits.projectedActivity))
          } else if (shape == null || shape == ApkFormFactor.PHONE) {
            if (glasses()) add(AgloseBridge.GLASSES)
          }
        }
        if (shape == ApkFormFactor.CAR && traits.carApp) add(AgloseBridge.CAR)
        if (oneProcess) addAll(listOf(AgloseBridge.PROCESSES, "one"))
        addAll(project)
        if (live) add(AgloseReload.LIVE)
        // As the simulator: a control channel gets no window unless asked for one.
        if (window ?: !control) add("--window")
        // Its last activity finished, or a crash: a client can `restart` it, as in the simulator.
        // An edit's reload does too.
        if (relaunch) add(AgloseBridge.RELAUNCH) else if (control || live) add("--keep-alive")
        if (!control) add("--no-control")
      }
    }

    /** The APK of the Gradle build that [project]'s options name. */
    private fun built(project: List<String>): File {
      val work = Files.createTempDirectory("aglose-build-").toFile()
      try {
        val (build, apk) =
          AgloseReload.build(project, work, System.err::println).use { it.assemble() }
        if (!build.ok) throw NotBuilt("the build failed\n" + build.errors.joinToString("\n"))
        return apk ?: throw NotBuilt("${build.tasks.joinToString()} built no APK")
      } catch (e: IllegalArgumentException) {
        throw NotBuilt(e.message ?: "$e")
      } finally {
        work.deleteRecursively()
      }
    }

    /** The snapshot that a launch of [apk] starts from, which must be one that apksim saved. */
    private fun saved(
      name: String,
      apk: File,
      snapshot: (String, File) -> File,
      startsFromData: () -> Boolean,
    ): File {
      if (!startsFromData()) {
        throw Unsupported(
          "this apksim build has no snapshots; name one with ${AgloseBridge.LAUNCHER_ENV}",
        )
      }
      val dir = runCatching {
        snapshot(name, apk)
      }
        .getOrElse { throw Unsupported(it.message ?: "$it") }
      if (!dir.resolve(AgloseSnapshots.ABOUT).isFile) {
        throw Unsupported("the snapshot $dir was saved in the simulator, not on apksim")
      }
      return dir
    }

    /**
     * What the `--state` files come to: the clock that apksim starts with, and the files themselves
     * for the bridge, which gives the app the other sections before its first screen.
     */
    private fun state(
      files: List<File>,
      device: String,
      stopsClock: () -> Boolean,
    ): List<String> {
      val entries =
        try {
          AgloseState.read(files, device)
        } catch (e: IllegalArgumentException) {
          throw Unsupported(e.message ?: "$e")
        }
      val (clock, rest) = AgloseState.clock(entries)
      for (entry in rest) {
        AgloseBridge.refusal(entry.command, entry.arguments.keys)?.let {
          throw Unsupported("a --state file's `${entry.command}`: $it")
        }
      }
      val passed =
        if (rest.isEmpty()) emptyList()
        else {
          files.flatMap { listOf(AgloseState.FLAG, it.absolutePath) } +
            listOf(AgloseState.DEVICE, device)
        }
      return passed + (clock?.let { clock(it, stopsClock) } ?: emptyList())
    }

    private fun clock(clock: JsonObject, stopsClock: () -> Boolean): List<String> {
      val options =
        try {
          AgloseState.options(clock)
        } catch (e: IllegalArgumentException) {
          throw Unsupported(e.message ?: "$e")
        }
      if (clock.boolean("frozen") == true && !stopsClock()) {
        throw Unsupported(
          "this apksim build cannot stop its clock; name one with ${AgloseBridge.LAUNCHER_ENV}",
        )
      }
      return options
    }

    private fun runtime(asked: String?, found: () -> File?): File =
      when (asked?.lowercase()) {
        null,
        "auto" ->
          found()
            ?: throw Unsupported(
              "a face in the Watch Face Format needs Google's runtime there: " +
                "`android-simulator dwf-runtime pull --from-adb`, --dwf-runtime <apk>, or " +
                "--dwf-runtime builtin for the simulator's own player",
            )
        "none",
        "rc" -> throw Unsupported("apksim has no --dwf-runtime $asked")
        else ->
          File(asked).absoluteFile.also {
            if (!it.isFile) throw Unsupported("no such --dwf-runtime APK: $it")
          }
      }

    /** apksim's `--device`: the display asked for, else the form factor's; null for its phone. */
    private fun device(form: ApkFormFactor?, size: String?): String? =
      when (form) {
        null,
        ApkFormFactor.PHONE -> size
        ApkFormFactor.WEAR -> size ?: "wear"
        ApkFormFactor.TV -> size ?: "tv"
        ApkFormFactor.XR,
        ApkFormFactor.GLIMMER,
        ApkFormFactor.CAR -> {
          val name = SURFACES.getValue(form)
          if (size == null) name
          else throw Unsupported("apksim's $name device takes no display size")
        }
        else -> throw Unsupported("apksim has no ${form.id} device")
      }

    private const val TOGETHER =
      "apksim takes a display's width and height together in --qualifiers"
    private val PEER = Regex("(listen|connect):/.+")
    private val PIXELS = Regex("[1-9]\\d*x[1-9]\\d*")

    /** `ro.build.tags=release-keys`; a value may hold another `=`, or be empty. */
    private val PROPERTY = Regex("[^=\\s]+=.*")
    private val PLACE = Regex("-?\\d+(\\.\\d+)?,-?\\d+(\\.\\d+)?")

    /**
     * `--device`'s names. apksim's own `foldable` has no hinge, so the one that folds is Pixel's.
     */
    private val PRESETS =
      mapOf(
        "phone" to emptyList(),
        "foldable" to listOf("--device", "pixel-10-pro-fold"),
        "foldable-folded" to listOf("--device", "pixel-10-pro-fold", "--fold", "closed"),
        "tablet" to listOf("--device", "tablet"),
        "desktop" to listOf("--device", "desktop"),
      )

    private fun traits(apk: File): Traits = runCatching {
      val signals =
        ZipFile(apk).use { zip ->
          ManifestSignals.read(
            zip.getInputStream(zip.getEntry("AndroidManifest.xml")).readBytes(),
          )
        }
      Traits(
        signals.projectedActivities.firstOrNull()?.let { "${signals.packageName}/$it" },
        signals.components.any {
          it.kind == "service" && ApkFormFactor.CAR_APP_SERVICE in it.actions
        },
        starts = signals.components.any { c -> c.categories.any { it in STARTED } },
        tiles = signals.components.any { TILE in it.actions },
      )
    }
      .getOrDefault(Traits())

    private const val TILE = "androidx.wear.tiles.action.BIND_TILE_PROVIDER"

    /** The categories of an activity apksim starts by itself. */
    private val STARTED =
      listOf("LAUNCHER", "LEANBACK_LAUNCHER", "HOME").map { "android.intent.category.$it" }

    /** The form factors that need a device of apksim's own, and its `--device` for each. */
    private val SURFACES =
      mapOf(
        ApkFormFactor.XR to "xr",
        ApkFormFactor.GLIMMER to "glasses",
        ApkFormFactor.CAR to "auto",
      )

    /** apksim's `--device-kind` of those it can give any size. */
    private val KINDS = mapOf(ApkFormFactor.WEAR to "watch", ApkFormFactor.TV to "tv")

    private class Display(
      val size: String? = null,
      val dpi: Int? = null,
      val locale: String? = null,
      val appearance: String? = null,
      /** `round` or `watch`, which a watch is on apksim whatever its size. */
      val watch: Boolean = false,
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
      var watch = false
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
          token == "round" || token == "watch" -> watch = true
          token == "port" -> portrait = true
          token == "land" -> portrait = false
          LOCALE.matches(token) -> locale = token.replace("-r", "-")
          else -> throw Unsupported("apksim starts with no `$token` in --qualifiers")
        }
      }
      val sized = width != null || height != null || portrait != null
      val dpi = density?.let { (it * 160).roundToInt() }
      val (w, h) = (width ?: 0) to (height ?: 0)
      if (sized && (w == 0 || h == 0)) {
        throw Unsupported(TOGETHER)
      }
      if (portrait != null && portrait != (h >= w)) {
        throw Unsupported("--qualifiers $qualifiers: ${w}x$h is the other orientation")
      }
      val size = if (sized) "${w}x$h@${density ?: 1.0}" else null
      return Display(size, dpi, locale, appearance, watch)
    }

    /** One APK, or a set of splits. */
    private val PACKAGES = setOf("apk", "apks", "xapk", "apkm")

    private const val SDK = 37
  }
}
