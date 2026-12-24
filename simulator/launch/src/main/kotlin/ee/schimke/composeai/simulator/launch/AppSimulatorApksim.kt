package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import ee.schimke.composeai.simulator.launch.sandbox.Seatbelt
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject

/**
 * One app on one device run by the Android CLI's apksim, in a jail: `android-simulator
 * apksim-bridge`, in place of the simulator's JVM. It answers the same control channel, less what
 * apksim cannot do, which its `ready` event's `capabilities` say.
 *
 * The app has no network: apksim connects as the process does, and the jail has nothing to connect
 * to but the proxy socket, which it knows nothing of.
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
    return when {
      host.sandbox == null -> "it runs an app's native code, so it needs a sandbox"
      host.sandbox?.sandbox is Seatbelt -> "it runs in a Linux sandbox only"
      AppSimulatorAdb.cliJars(host) == null ->
        "the android-simulator distribution has no command (`lib/`)"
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
    require(launch.apks.size == 1 && launch.installs.values.all { it.isEmpty() }) {
      "an apksim session is one app on one device"
    }
    require(launch.deferred.isEmpty() && launch.restoreData.isEmpty() && launch.plugins.isEmpty()) {
      "an apksim session starts at once, afresh and without plugins"
    }
    val (device, given) = launch.apks.entries.first()
    require(device in devices) { "apksim is no ${device.id}" }
    unavailableReason(host)?.let { throw IllegalStateException(it) }
    val sandbox = checkNotNull(host.sandbox)
    sandbox.unavailableReason()?.let {
      throw IllegalStateException("the simulator's sandbox cannot run here: $it")
    }
    val java = AppSimulatorLauncher.javaBinary(host.java)
    checkNotNull(java) { "apksim-bridge needs Java 21+" }
    val apk = given.absoluteFile
    val app = AppSimulatorApp(device, ApkPackage.name(apk) ?: apk.nameWithoutExtension)
    val session =
      AppSimulatorLauncher.Session(
        apps = listOf(app),
        launched = listOf(app),
        launchApp = { startBridge(it, apk, launch, host, java.absoluteFile) },
        buses = emptyMap(),
        hubs = emptyList(),
        sdcards = emptyList(),
        held = emptyList(),
        onEvent = onEvent,
        closedFlag = AtomicBoolean(false),
        // Its data is the jail's, gone with it: a session that ended does not come back empty.
        maxStarts = 1,
      )
    try {
      session.ensure(app)
    } catch (e: Throwable) {
      session.close()
      throw e
    }
    return session
  }

  private fun startBridge(
    app: AppSimulatorApp,
    apk: File,
    launch: AppSimulatorLaunch,
    host: AppSimulatorHost,
    java: File,
  ): AppSimulatorLauncher.DeviceProcess {
    val cli = checkNotNull(host.apksimHome).absoluteFile
    val jail = checkNotNull(host.sandbox).simulator()
    try {
      val command =
        command(
          java = java,
          cliJars =
            checkNotNull(AppSimulatorAdb.cliJars(host)) { "the distribution has no command" },
          android = android(cli),
          apk = apk,
          device = app.device,
          setup = launch.setups[app.device],
          home = jail.home,
          tmp = jail.tmp,
        )
      val jailed =
        jail.wrap(
          command,
          reads =
            setOfNotNull(
              SandboxPolicy.jdkOf(java),
              apk,
              AppSimulatorAdb.home(host),
              android(cli),
            ),
          readAt = provision(cli, jail.home),
        )
      val process = host.processBuilder(jailed).redirectError(ProcessBuilder.Redirect.PIPE).start()
      return AppSimulatorLauncher.DeviceProcess(app, process, jail)
    } catch (e: Throwable) {
      runCatching { jail.close() }
      throw e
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
  ): List<String> = buildList {
    add("/usr/bin/env")
    // ApksimCli.ANDROID_ENV, in the CLI's module.
    add("ANDROID_SIMULATOR_APKSIM_ANDROID=${android.path}")
    add("TMPDIR=${tmp.path}")
    add(java.path)
    addAll(listOf("-Xmx$BRIDGE_HEAP", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1"))
    add("-Djava.awt.headless=true")
    add("-Djava.io.tmpdir=${tmp.path}")
    // Java reads user.home from the account's passwd entry, not HOME.
    add("-Duser.home=${home.path}")
    add("-cp")
    add(cliJars.joinToString(File.pathSeparator) { it.path })
    add(AppSimulatorAdb.MAIN_CLASS)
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
