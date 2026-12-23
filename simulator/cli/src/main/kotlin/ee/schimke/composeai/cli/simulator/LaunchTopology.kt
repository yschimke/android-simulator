package ee.schimke.composeai.cli.simulator

import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull

/**
 * What `android-simulator` runs: devices, each with one or more apps, every app in a simulator JVM
 * of its own. `--app <device>:<apk>` names it directly; the APK argument, `--pair` and `--install`
 * are shorthands (the phone's first app, the watch's, another app beside the first). Apps on one
 * device share its device bus (`DeviceBus`); devices share the Wearable Data Layer, each one node,
 * which delivers between the same package on both sides.
 */
internal object LaunchTopology {

  /**
   * One app of the topology, on [device]. A [lazy] app (`--apps`) is installed but its simulator is
   * started only when something needs it. [named] when `--app` named its device, rather than the
   * launcher calling it `phone` or `watch` for the APK argument, `--pair` or `--install`. A
   * [process] is one of an app's processes other than its default one (`android:process=":remote"`,
   * fully named): a simulator of the same APK that runs only that process's components, started
   * when something calls into them.
   */
  data class App(
    val device: String,
    val apk: File,
    val lazy: Boolean = false,
    val named: Boolean = false,
    val process: String? = null,
  )

  /**
   * [apps] with each app's other processes ([processesOf]: its default process first, then the
   * others) after it, each a lazy [App.process] of the same APK.
   */
  fun withProcesses(apps: List<App>, processesOf: (File) -> List<String>): List<App> =
    apps.flatMap { app ->
      if (app.process != null) return@flatMap listOf(app)
      listOf(app) + processesOf(app.apk).drop(1).map { app.copy(lazy = true, process = it) }
    }

  /** The apps' [App.process]es of [app]'s APK on its device, [app] among them: its processes. */
  fun processesOf(apps: List<App>, app: App): List<App> = apps.filter {
    it.device == app.device && it.apk == app.apk
  }

  /** What runs a device's app: this simulator, or the Android CLI's `android apksim`. */
  const val ROBOLECTRIC = "robolectric"
  const val APKSIM = "apksim"

  /**
   * `--backend <device>=<backend>` (repeatable): each device's backend, [ROBOLECTRIC] for any not
   * named. An [APKSIM] device runs its one app through `android-simulator apksim-bridge`: on the
   * control channel as any device is, but on neither the device bus nor the Data Layer, which
   * apksim cannot join; the first device stays [ROBOLECTRIC].
   */
  fun backends(specs: List<String>, apps: List<App>): Map<String, String> {
    // One with no device is the whole launch's (AgloseLaunch).
    val backends =
      specs
        .filter { it != ROBOLECTRIC }
        .associate { spec ->
          val (device, backend) =
            spec.split('=', limit = 2).takeIf { it.size == 2 }
              ?: throw IllegalArgumentException(
                "--backend takes <device>=<backend>, as watch=apksim; not $spec",
              )
          require(backend == ROBOLECTRIC || backend == APKSIM) {
            "--backend: unknown backend $backend ($ROBOLECTRIC or $APKSIM)"
          }
          device to backend
        }
    val devices = devices(apps)
    for ((device, backend) in backends) {
      require(device in devices) {
        "--backend names $device, which is not a device of this launch (${devices.joinToString()})"
      }
      if (backend != APKSIM) continue
      require(device != apps.first().device) {
        "--backend: the first device ($device) runs in this simulator; apksim takes another device"
      }
      val own = apps.filter { it.device == device && it.process == null }
      require(own.size == 1 && !own.single().lazy) {
        "--backend: an apksim device runs one app, started at launch; $device has ${own.size}"
      }
    }
    return backends
  }

  /** A device name: lower case, a letter first; `watch` or `watch-…` is a Wear OS watch. */
  private val DEVICE = Regex("[a-z][a-z0-9-]*")

  /** `--app`'s `<device>:<apk>`. */
  fun parse(spec: String): App {
    val colon = spec.indexOf(':')
    require(colon > 0) {
      "--app takes <device>:<apk>, as phone:app.apk or watch:wear.apk; not $spec"
    }
    val device = spec.substring(0, colon)
    require(DEVICE.matches(device)) {
      "--app's device is a lower-case name, as phone, watch or tablet; not $device"
    }
    return App(device, File(spec.substring(colon + 1)).absoluteFile, named = true)
  }

  /** apksim's `--profile` for each form factor it has one for; the others it cannot run. */
  val APKSIM_PROFILES: Map<String, String> =
    mapOf(
      ApkFormFactor.PHONE.id to "phone",
      ApkFormFactor.WEAR.id to "wear",
      ApkFormFactor.TV.id to "tv",
      ApkFormFactor.CAR.id to "auto",
    )

  /** [form]'s apksim profile, or why apksim cannot run it. */
  fun apksimProfile(form: ApkFormFactor): String =
    APKSIM_PROFILES[form.id]
      ?: throw IllegalArgumentException(
        "apksim has no ${form.id} profile (it runs ${APKSIM_PROFILES.keys.joinToString()}); " +
          "run this device in the simulator instead",
      )

  /**
   * The form factor implied by a `--app` device name (`watch`, `tv`, `glimmer`, `glasses`, `xr`,
   * `quest`, `car`, `phone`, or `<name>-…`); null for a custom name so APK detection decides.
   */
  fun formFactorHint(device: String): ApkFormFactor? {
    fun matches(prefix: String): Boolean = device == prefix || device.startsWith("$prefix-")
    return when {
      matches("watch") -> ApkFormFactor.WEAR
      matches("tv") -> ApkFormFactor.TV
      matches("glimmer") || matches("glasses") -> ApkFormFactor.GLIMMER
      matches("xr") -> ApkFormFactor.XR
      matches("quest") -> ApkFormFactor.QUEST
      matches("car") -> ApkFormFactor.CAR
      matches("phone") -> ApkFormFactor.PHONE
      else -> null
    }
  }

  fun isWatch(device: String): Boolean = formFactorHint(device) == ApkFormFactor.WEAR

  /** The devices of [apps], in the order their first app appears. */
  fun devices(apps: List<App>): List<String> = apps.map { it.device }.distinct()

  /** The other apps sharing [app]'s device: neither itself nor its own processes. */
  fun deviceMates(apps: List<App>, app: App): List<App> = apps.filter {
    it.device == app.device && it.apk != app.apk && it.process == null
  }

  /** Whether [app] is its device's first, the one on screen. */
  fun isFirstOnDevice(apps: List<App>, app: App): Boolean =
    apps.first { it.device == app.device } === app

  /**
   * Each app's name on the control channel, in [apps]' order, and the aliases a command may use
   * instead: an app alone on its device is the device (`phone`, `watch`, as with `--pair`); apps
   * sharing one are `<device>/<package>`, and the device's name is its first app.
   */
  fun names(apps: List<App>, packageOf: (File) -> String): Pair<List<String>, Map<String, String>> {
    // An app's other processes are named by their process name: `<device>/<package>:remote`.
    val packages = apps.map { it.process ?: packageOf(it.apk) }
    for (device in devices(apps)) {
      val onDevice = apps.indices.filter { apps[it].device == device }.map { packages[it] }
      onDevice
        .groupBy { it }
        .filterValues { it.size > 1 }
        .keys
        .firstOrNull()
        ?.let {
          throw IllegalArgumentException(
            "$it is on $device twice: each app on a device is one package",
          )
        }
    }
    val names = apps.mapIndexed { i, app ->
      if (apps.count { it.device == app.device } == 1) app.device
      else "${app.device}/${packages[i]}"
    }
    val aliases = mutableMapOf<String, String>()
    for ((i, app) in apps.withIndex()) {
      if (names[i] != app.device && app.device !in aliases) aliases[app.device] = names[i]
      // A command may name an app by its package alone when only one device has it.
      if (packages.count { it == packages[i] } == 1) aliases.putIfAbsent(packages[i], names[i])
    }
    return names to aliases
  }

  /**
   * The routes of the control channel's names, kept as the devices' screens change: a device's name
   * goes to the app on its screen, its first until another comes forward (`DeviceApps`'s
   * `foreground` event, `"onScreen":true`).
   */
  class Screens(apps: List<App>, private val names: List<String>, aliases: Map<String, String>) {
    /** Each name of an app sharing its device, to that device. */
    private val deviceOf =
      apps.indices
        .filter { names[it] != apps[it].device }
        .associate { names[it] to apps[it].device }

    /** For `PairedLaunch`: read as each command is routed. */
    val aliases: MutableMap<String, String> = ConcurrentHashMap(aliases)

    /** Follows [line], a JSON line a simulator printed with its `device` added. */
    fun follow(line: String) {
      if (!line.contains("\"foreground\"")) return
      val json = runCatching { Json.parseToJsonElement(line) as? JsonObject }.getOrNull() ?: return
      if ((json["event"] as? JsonPrimitive)?.content != "foreground") return
      if ((json["onScreen"] as? JsonPrimitive)?.booleanOrNull != true) return
      val name = (json["device"] as? JsonPrimitive)?.content ?: return
      val device = deviceOf[name] ?: return
      aliases[device] = name
    }
  }
}
