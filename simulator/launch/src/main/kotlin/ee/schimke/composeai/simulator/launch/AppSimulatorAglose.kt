package ee.schimke.composeai.simulator.launch

import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * One app on one device, or a phone and a watch paired, run by
 * [aglose's apksim](https://github.com/aglose/apksim), each device in a jail: `android-simulator
 * <apk> --backend aglose`, in place of the simulator's JVM. It answers the same control channel,
 * less what apksim cannot do, which its `ready` event's `capabilities` say.
 *
 * [AppSimulatorApksim] is the Android CLI's apksim, which is unrelated. The app's network is the
 * simulator's own: none, or the jail's proxy and the hosts that lets it reach.
 */
public object AppSimulatorAglose {
  /** What [AppSimulatorHost.agloseApksim]'s backend is called, here and on the command line. */
  public const val ID: String = "aglose"

  /** The API level apksim's framework is; there is no other. */
  public const val SDK: Int = 37

  /** The devices whose display apksim can give any size; the others have the one they have. */
  private val SIZED =
    setOf(AppSimulatorDevice.PHONE, AppSimulatorDevice.WATCH, AppSimulatorDevice.TV)

  /** The devices it can be. */
  public val devices: Set<AppSimulatorDevice> =
    SIZED + setOf(AppSimulatorDevice.CAR, AppSimulatorDevice.XR, AppSimulatorDevice.GLIMMER)

  /** The networks `--backend aglose` starts on. */
  private val NETWORKS = setOf("wifi", "cellular", "offline")

  /**
   * The control commands that set a device up as an app expects it, and the arguments that apksim
   * takes of each: `AgloseBridge.FIELDS`, in the CLI's module, says it of a running one.
   */
  public val SETS: Map<String, Set<String>> =
    mapOf(
      "battery" to setOf("level", "plugged", "charging", "powerSave"),
      "bluetooth" to
        setOf("op", "address", "name", "profiles", "uuids", "rfcomm", "battery", "level") +
          setOf("socket", "value"),
      "clipboard" to setOf("text"),
      "fontScale" to setOf("value"),
      "genai" to
        setOf("status", "downloadOutcome", "modelName", "tokenLimit", "tokensPerSecond") +
          setOf("replies", "rules"),
      "location" to setOf("lat", "lng"),
      "network" to setOf("mode", "wifi", "data", "latencyMs", "kbps"),
      "permissions" to setOf("policy", "grant", "deny", "reset"),
      "qualifiers" to setOf("value"),
      "timezone" to setOf("value"),
    )

  /**
   * What apksim lacks of [command] with [arguments], one that sets a device up, before there is a
   * session to ask; null when it has it all.
   */
  public fun lacks(command: String, arguments: JsonObject): String? {
    val takes = SETS[command] ?: return "`$command`"
    val others = arguments.keys - takes
    if (others.isNotEmpty()) return "`${others.min()}` in `$command`"
    val (argument, values) = VALUES[command] ?: return null
    val value = (arguments[argument] as? JsonPrimitive)?.contentOrNull ?: return null
    if (value !in values) return "`$value` in `$command`"
    val slowed = arguments.keys.firstOrNull { it == "latencyMs" || it == "kbps" }
    return if (value == "offline" && slowed != null) "`$slowed` of an offline `$command`" else null
  }

  /** The argument of a command that apksim takes only these values of. */
  private val VALUES: Map<String, Pair<String, Set<String>>> =
    mapOf(
      // A connected device, not a BLE peripheral.
      "bluetooth" to
        ("op" to
          setOf("status", "enable", "disable", "connect", "disconnect", "remove", "battery") +
            setOf("rfcomm", "rfcommClose")),
      "network" to ("mode" to NETWORKS),
    )

  /** The bridge's own heap: it relays, and reads the app's log and its traffic. */
  private const val BRIDGE_HEAP = "192m"

  /** Null when [host] can start sessions on it; otherwise why not, in a few words. */
  public fun unavailableReason(host: AppSimulatorHost): String? {
    val apksim = host.agloseApksim ?: return "no apksim is installed for it"
    return AppSimulatorBridge.unavailableReason(host)
      ?: if (launcher(apksim).canExecute()) null else "$apksim has no apksim"
  }

  /** Whether [host]'s apksim has a home screen on a phone ([AppSimulatorLaunch.launcher]). */
  public fun hasHomeScreen(host: AppSimulatorHost): Boolean =
    host.agloseApksim?.let { hasHomeScreen(launcher(it)) } == true

  // An older build has `--launcher` too, which does nothing on a phone.
  private fun hasHomeScreen(launcher: File): Boolean = runCatching {
    "-Dapksim.home=true" in launcher.readText()
  }
    .getOrDefault(false)

  /**
   * Starts [launch]'s app on apksim, or its phone and watch, whose apps share the Wearable Data
   * Layer; [onEvent] as [AppSimulatorLauncher.start]'s. Its API level is [SDK] whatever [launch]
   * says.
   *
   * @throws IllegalArgumentException when [launch] is something else, or not on [devices].
   * @throws IllegalStateException when [unavailableReason] says why.
   */
  public fun start(
    launch: AppSimulatorLaunch,
    host: AppSimulatorHost,
    onEvent: (AppSimulatorDevice, JsonObject) -> Unit = { _, _ -> },
  ): AppSimulatorSession {
    val apps = AppSimulatorBridge.apps(launch, devices, ID, pairs = true, restores = true)
    unavailableReason(host)?.let { throw IllegalStateException(it) }
    val apksim = checkNotNull(host.agloseApksim).absoluteFile
    return AppSimulatorBridge.start(launch, host, apps, onEvent) { place, setup ->
      val device = place.app.device
      val data = launch.restoreData[device]?.absoluteFile
      data?.let { AppDataArchive.forApksim(it, place.app.packageName) }
      val dwfRuntime =
        launch.dwfRuntime?.absoluteFile?.takeIf {
          device == AppSimulatorDevice.WATCH && ApkPackage.isWatchFaceFormat(place.apk)
        }
      AppSimulatorBridge.Plan(
        command =
          command(
            java = place.java,
            cliJars = place.cliJars,
            launcher = launcher(apksim),
            apk = place.apk,
            device = device,
            setup = setup,
            home = place.home,
            tmp = place.tmp,
            network = network(launch, device),
            systemUi =
              launch.launcher &&
                (device == AppSimulatorDevice.WATCH ||
                  device == AppSimulatorDevice.PHONE && hasHomeScreen(launcher(apksim))),
            proxySocket = place.proxySocket,
            peer = place.shared?.let { peer(device, it) },
            data = data,
            dwfRuntime = dwfRuntime,
            state =
              launch.state?.let { state ->
                File(place.home, "state.json").apply { writeText(state.toString()) }
              },
          ),
        reads = setOfNotNull(apksim, data, dwfRuntime),
      )
    }
  }

  /** A paired watch is on its phone's network over Bluetooth, which apksim has as Wi-Fi. */
  internal fun network(launch: AppSimulatorLaunch, device: AppSimulatorDevice): String? {
    val paired = launch.apks.size > 1 && device == AppSimulatorDevice.WATCH
    return launch.network?.let { if (paired && it != "offline") "wifi" else it }
  }

  /** `--peer`: the phone listens in [shared] and the watch, whenever it starts, looks for it. */
  internal fun peer(device: AppSimulatorDevice, shared: File): String =
    (if (device == AppSimulatorDevice.PHONE) "listen:" else "connect:") + File(shared, "dl.sock")

  /** The bridge's command line, its variables set by `env` in the jail. Pure, for tests. */
  internal fun command(
    java: File,
    cliJars: List<File>,
    launcher: File,
    apk: File,
    device: AppSimulatorDevice,
    setup: AppSimulatorDeviceSetup?,
    home: File,
    tmp: File,
    network: String?,
    systemUi: Boolean,
    proxySocket: String?,
    state: File? = null,
    peer: String? = null,
    data: File? = null,
    dwfRuntime: File? = null,
  ): List<String> = buildList {
    add("/usr/bin/env")
    // AgloseBridge.LAUNCHER_ENV, in the CLI's module.
    add("ANDROID_SIMULATOR_AGLOSE_APKSIM=${launcher.path}")
    add("TMPDIR=${tmp.path}")
    addAll(AppSimulatorBridge.jvm(java, BRIDGE_HEAP, cliJars, home, tmp, proxySocket))
    addAll(listOf(apk.path, "--backend", ID, "--control", "stdio", "--headless", "--relaunch"))
    // A host pauses an idle session (`SIGSTOP`), which its watchdog takes for an app that hangs.
    addAll(listOf("--anr-timeout", "0"))
    if (systemUi) add("--launcher")
    state?.let { addAll(listOf("--state", it.path)) }
    peer?.let { addAll(listOf("--peer", it)) }
    data?.let { addAll(listOf("--from-snapshot", it.path)) }
    dwfRuntime?.let { addAll(listOf("--dwf-runtime", it.path)) }
    addAll(listOf("--form-factor", device.formFactor))
    // Its other kinds of network (a VPN, a captive portal) apksim does not start on: Wi-Fi there.
    network?.let { addAll(listOf("--network", if (it in NETWORKS) it else "wifi")) }
    if (device !in SIZED) return@buildList
    val preset = setup?.preset
    if (preset != null) addAll(listOf("--device", preset))
    else setup?.qualifiers?.let { addAll(listOf("--qualifiers", it)) }
  }

  private fun launcher(apksim: File) = File(apksim, "apksim")
}
