package ee.schimke.composeai.simulator.launch

import java.io.File
import kotlinx.serialization.json.JsonObject

/**
 * One app on one device run by the Android CLI's apksim, in a jail: `android-simulator
 * apksim-bridge`, in place of the simulator's JVM. It answers the same control channel, less what
 * apksim cannot do, which its `ready` event's `capabilities` say.
 *
 * The app's network is the simulator's own: none, or the jail's proxy and the hosts that lets it
 * reach.
 */
public object AppSimulatorApksim {
  /** What [AppSimulatorHost.apksimHome]'s backend is called, here and in its `ready` event. */
  public const val ID: String = "apksim"

  /** The API level apksim's framework is; there is no other. */
  public const val SDK: Int = 37

  /** apksim's profile for each device it can be. */
  private val PROFILES =
    mapOf(
      AppSimulatorDevice.PHONE to "phone",
      AppSimulatorDevice.WATCH to "wear",
      AppSimulatorDevice.TV to "tv",
      AppSimulatorDevice.CAR to "auto",
    )

  /** Its profiles for [AppSimulatorDeviceSetup.preset]s. */
  private val PRESETS =
    mapOf(
      "phone" to "phone",
      "foldable" to "foldable",
      "foldable-folded" to "phone",
      "tablet" to "tablet",
    )

  /** The devices it can be. */
  public val devices: Set<AppSimulatorDevice>
    get() = PROFILES.keys

  /** The bridge's own heap: it relays, one screenshot at a time. */
  private const val BRIDGE_HEAP = "128m"

  /** The app's apksim instance: one a jail, whose own `$HOME` holds it. Short, for its socket. */
  private const val INSTANCE = "app"

  /** Null when [host] can start apksim sessions; otherwise why not, in a few words. */
  public fun unavailableReason(host: AppSimulatorHost): String? {
    val home = host.apksimHome ?: return "no Android CLI is installed for it"
    AppSimulatorBridge.unavailableReason(host)?.let {
      return it
    }
    return when {
      !android(home).canExecute() || !File(home, CLI_BINARY).canExecute() ->
        "$home has no Android CLI"
      installed(home).none { File(it, "apksim").isDirectory } ->
        "$home has no apksim: run `android apksim -- version` there once"
      else -> null
    }
  }

  /**
   * Starts [launch]'s one app on apksim; [onEvent] as [AppSimulatorLauncher.start]'s. Its API level
   * is [SDK] whatever [launch] says.
   *
   * @throws IllegalArgumentException when [launch] is more than one app on one of [devices].
   * @throws IllegalStateException when [unavailableReason] says why.
   */
  public fun start(
    launch: AppSimulatorLaunch,
    host: AppSimulatorHost,
    onEvent: (AppSimulatorDevice, JsonObject) -> Unit = { _, _ -> },
  ): AppSimulatorSession {
    val app = AppSimulatorBridge.app(launch, devices, ID)
    unavailableReason(host)?.let { throw IllegalStateException(it) }
    val cli = checkNotNull(host.apksimHome).absoluteFile
    return AppSimulatorBridge.start(launch, host, app, onEvent) { place ->
      AppSimulatorBridge.Plan(
        command =
          command(
            java = place.java,
            cliJars = place.cliJars,
            android = android(cli),
            apk = place.apk,
            device = app.device,
            setup = launch.setups[app.device],
            home = place.home,
            tmp = place.tmp,
            proxySocket = place.proxySocket,
          ),
        reads = setOf(android(cli)),
        readAt = provision(cli, place.home),
      )
    }
  }

  /**
   * Makes [home] an Android CLI's home that already has all of [cli]'s, and returns what to mount
   * there. The CLI locks and writes beside what it downloaded, so the directories are the jail's
   * own, and only what is in them, close to a gigabyte, is [cli]'s, read-only. The two files say
   * that it looked for an update just now and that its notice was shown: it could do neither here.
   */
  internal fun provision(cli: File, home: File): Map<File, File> {
    val state = File(home, ".android/cli")
    val mounts = buildMap {
      put(File(home, CLI_BINARY), File(cli, CLI_BINARY))
      for (source in installed(cli)) put(File(home, source.relativeTo(cli).path), source)
    }
    mounts.keys.forEach { it.parentFile.mkdirs() }
    File(state, "last_update_check").writeText("${System.currentTimeMillis()}")
    File(state, "tos_displayed").writeText("1")
    return mounts
  }

  /** The bridge's command line, its variables set by `env` in the jail. Pure, for tests. */
  internal fun command(
    java: File,
    cliJars: List<File>,
    android: File,
    apk: File,
    device: AppSimulatorDevice,
    setup: AppSimulatorDeviceSetup?,
    home: File,
    tmp: File,
    proxySocket: String?,
  ): List<String> = buildList {
    add("/usr/bin/env")
    // ApksimCli.ANDROID_ENV, in the CLI's module.
    add("ANDROID_SIMULATOR_APKSIM_ANDROID=${android.path}")
    add("TMPDIR=${tmp.path}")
    addAll(AppSimulatorBridge.jvm(java, BRIDGE_HEAP, cliJars, home, tmp, proxySocket))
    addAll(listOf("apksim-bridge", apk.path, "--headless", "--relaunch", "--instance", INSTANCE))
    addAll(listOf("--profile", PRESETS[setup?.preset] ?: PROFILES.getValue(device)))
    if (setup?.preset == null) setup?.qualifiers?.let { addAll(listOf("--qualifiers", it)) }
  }

  private const val CLI_BINARY = ".android/bin/android-cli"

  private fun android(home: File) = File(home, "bin/android")

  /** What the CLI downloaded into [home]: its own code's bundles, and its packs (apksim). */
  private fun installed(home: File): List<File> =
    listOf("bundles", "packs").flatMap { kind ->
      File(home, ".android/cli/$kind").listFiles(File::isDirectory).orEmpty().sorted()
    }
}
