package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy
import ee.schimke.composeai.simulator.launch.sandbox.Seatbelt
import java.io.Closeable
import java.io.File
import java.nio.file.Files
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject

/**
 * An app on a device, or on each of a pair, run by another engine than the simulator, in a jail:
 * the command line tool's bridge to that engine ([AppSimulatorApksim], [AppSimulatorAglose]) in
 * place of the simulator's JVM, on the same control channel.
 */
internal object AppSimulatorBridge {
  /** What a session's jail has, for its [Plan]. */
  class Place(
    val app: AppSimulatorApp,
    val java: File,
    val cliJars: List<File>,
    val apk: File,
    val home: File,
    val tmp: File,
    /** The jail's filtering proxy, where the session's app has a network ([SandboxProxy]). */
    val proxySocket: String? = null,
    /** A directory that a pair's jails share, for the socket their bridges' engines meet on. */
    val shared: File? = null,
  )

  /** A bridge's command line, and what it reads besides the JDK, the APK and the distribution. */
  class Plan(
    val command: List<String>,
    val reads: Set<File>,
    val readAt: Map<File, File> = emptyMap(),
  )

  /** Null when [host] can run a bridge in a jail; otherwise why not, in a few words. */
  fun unavailableReason(host: AppSimulatorHost): String? =
    when {
      host.sandbox == null -> "it runs an app's native code, so it needs a sandbox"
      host.sandbox?.sandbox is Seatbelt -> "it runs in a Linux sandbox only"
      AppSimulatorAdb.cliJars(host) == null ->
        "the android-simulator distribution has no command (`lib/`)"
      else -> null
    }

  /**
   * [launch]'s app, or with [pairs] each app of its phone and watch.
   *
   * @throws IllegalArgumentException when [launch] is something else, or not on [devices].
   */
  fun apps(
    launch: AppSimulatorLaunch,
    devices: Set<AppSimulatorDevice>,
    backend: String,
    pairs: Boolean = false,
    restores: Boolean = false,
  ): List<AppSimulatorApp> {
    val pair = pairs && launch.apks.keys == PAIR
    require((launch.apks.size == 1 || pair) && launch.installs.values.all { it.isEmpty() }) {
      "a session on $backend is one app on one device" +
        if (pairs) ", or a phone and a watch" else ""
    }
    require(restores || launch.restoreData.isEmpty()) { "a session on $backend starts afresh" }
    require(launch.plugins.isEmpty()) { "a session on $backend starts without plugins" }
    return launch.apks.map { (device, apk) ->
      require(device in devices) { "$backend is no ${device.id}" }
      AppSimulatorApp(device, ApkPackage.name(apk) ?: apk.nameWithoutExtension)
    }
  }

  private val PAIR = setOf(AppSimulatorDevice.PHONE, AppSimulatorDevice.WATCH)

  /**
   * Starts [apps] as [plan] says, each in a jail of its own; those of [launch]'s deferred devices
   * when they are asked for. [plan] is given the device's setup of that time.
   */
  fun start(
    launch: AppSimulatorLaunch,
    host: AppSimulatorHost,
    apps: List<AppSimulatorApp>,
    onEvent: (AppSimulatorDevice, JsonObject) -> Unit,
    plan: (Place, AppSimulatorDeviceSetup?) -> Plan,
  ): AppSimulatorSession {
    val sandbox = checkNotNull(host.sandbox)
    sandbox.unavailableReason()?.let {
      throw IllegalStateException("the simulator's sandbox cannot run here: $it")
    }
    val java = AppSimulatorLauncher.javaBinary(host.java)?.absoluteFile
    checkNotNull(java) { "a bridge needs Java 21+" }
    val shared =
      if (apps.size == 1) null
      else {
        sandbox.workDir.absoluteFile.mkdirs()
        Files.createTempDirectory(sandbox.workDir.absoluteFile.toPath(), "s-").toFile()
      }
    val setups = ConcurrentHashMap(launch.setups)
    val eager = apps.filter { it.device !in launch.deferred }
    val session =
      AppSimulatorLauncher.Session(
        apps = apps,
        launched = eager,
        launchApp = { app ->
          val apk = launch.apks.getValue(app.device).absoluteFile
          launchBridge(app, apk, host, java, shared) { plan(it, setups[app.device]) }
        },
        deferred = launch.deferred,
        deviceStarts = launch.deferred.associateWith { d -> apps.filter { it.device == d } },
        setSetup = { device, setup -> setups[device] = setup },
        buses = emptyMap(),
        hubs = emptyList(),
        sdcards = emptyList(),
        // What the apps left there may be links to anywhere: deleted, never followed.
        held = listOfNotNull(shared?.let { Closeable { SandboxFiles.deleteTree(it) } }),
        onEvent = onEvent,
        closedFlag = AtomicBoolean(false),
        // Its data is the jail's, gone with it: a session that ended does not come back empty.
        maxStarts = 1,
      )
    try {
      eager.forEach(session::ensure)
    } catch (e: Throwable) {
      session.close()
      throw e
    }
    return session
  }

  private fun launchBridge(
    app: AppSimulatorApp,
    apk: File,
    host: AppSimulatorHost,
    java: File,
    shared: File?,
    plan: (Place) -> Plan,
  ): AppSimulatorLauncher.DeviceProcess {
    val jail = checkNotNull(host.sandbox).simulator()
    try {
      val cliJars =
        checkNotNull(AppSimulatorAdb.cliJars(host)) { "the distribution has no command" }
      val planned =
        plan(
          Place(
            app,
            java,
            cliJars,
            apk,
            jail.home,
            jail.tmp,
            jail.properties[SimulatorJvm.PROPERTY_PROXY_SOCKET],
            shared,
          ),
        )
      val jailed =
        jail.wrap(
          planned.command,
          reads =
            setOfNotNull(SandboxPolicy.jdkOf(java), apk, AppSimulatorAdb.home(host)) +
              planned.reads,
          readAt = planned.readAt,
          extraWrite = setOfNotNull(shared),
        )
      val process =
        ChildProcesses.start(
          host.processBuilder(jailed).redirectError(ProcessBuilder.Redirect.PIPE),
        )
      return AppSimulatorLauncher.DeviceProcess(app, process, jail)
    } catch (e: Throwable) {
      runCatching { jail.close() }
      throw e
    }
  }

  /**
   * The JVM of a bridge, up to the command line tool's main class. [proxySocket] is [Place]'s: the
   * bridge points its engine at it, which knows only a port.
   */
  fun jvm(
    java: File,
    heap: String,
    cliJars: List<File>,
    home: File,
    tmp: File,
    proxySocket: String?,
  ): List<String> =
    listOf(java.path, "-Xmx$heap", "-XX:+UseSerialGC", "-XX:TieredStopAtLevel=1") +
      listOf("-Djava.awt.headless=true", "-Djava.io.tmpdir=${tmp.path}") +
      listOfNotNull(proxySocket?.let { "-D${SimulatorJvm.PROPERTY_PROXY_SOCKET}=$it" }) +
      // Java reads user.home from the account's passwd entry, not HOME.
      listOf("-Duser.home=${home.path}", "-cp") +
      listOf(
        cliJars.joinToString(File.pathSeparator) { it.path },
        AppSimulatorAdb.MAIN_CLASS,
      )
}
