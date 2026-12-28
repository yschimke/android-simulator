package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import ee.schimke.composeai.simulator.launch.sandbox.SandboxProxy
import ee.schimke.composeai.simulator.launch.sandbox.Seatbelt
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonObject

/**
 * One app on one device run by another engine than the simulator, in a jail: the command line
 * tool's bridge to that engine ([AppSimulatorApksim], [AppSimulatorAglose]) in place of the
 * simulator's JVM, on the same control channel.
 */
internal object AppSimulatorBridge {
  /** What a session's jail has, for its [Plan]. */
  class Place(
    val java: File,
    val cliJars: List<File>,
    val apk: File,
    val home: File,
    val tmp: File,
    /** The jail's filtering proxy, where the session's app has a network ([SandboxProxy]). */
    val proxySocket: String? = null,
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
   * [launch]'s one app.
   *
   * @throws IllegalArgumentException when [launch] is more than one app on one of [devices].
   */
  fun app(
    launch: AppSimulatorLaunch,
    devices: Set<AppSimulatorDevice>,
    backend: String,
  ): AppSimulatorApp {
    require(launch.apks.size == 1 && launch.installs.values.all { it.isEmpty() }) {
      "a session on $backend is one app on one device"
    }
    require(launch.deferred.isEmpty() && launch.restoreData.isEmpty() && launch.plugins.isEmpty()) {
      "a session on $backend starts at once, afresh and without plugins"
    }
    val (device, apk) = launch.apks.entries.first()
    require(device in devices) { "$backend is no ${device.id}" }
    return AppSimulatorApp(device, ApkPackage.name(apk) ?: apk.nameWithoutExtension)
  }

  /** Starts [app] as [plan] says, in a jail of its own. */
  fun start(
    launch: AppSimulatorLaunch,
    host: AppSimulatorHost,
    app: AppSimulatorApp,
    onEvent: (AppSimulatorDevice, JsonObject) -> Unit,
    plan: (Place) -> Plan,
  ): AppSimulatorSession {
    checkNotNull(host.sandbox).unavailableReason()?.let {
      throw IllegalStateException("the simulator's sandbox cannot run here: $it")
    }
    val java = AppSimulatorLauncher.javaBinary(host.java)?.absoluteFile
    checkNotNull(java) { "a bridge needs Java 21+" }
    val apk = launch.apks.getValue(app.device).absoluteFile
    val session =
      AppSimulatorLauncher.Session(
        apps = listOf(app),
        launched = listOf(app),
        launchApp = { launchBridge(it, apk, host, java, plan) },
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

  private fun launchBridge(
    app: AppSimulatorApp,
    apk: File,
    host: AppSimulatorHost,
    java: File,
    plan: (Place) -> Plan,
  ): AppSimulatorLauncher.DeviceProcess {
    val jail = checkNotNull(host.sandbox).simulator()
    try {
      val cliJars =
        checkNotNull(AppSimulatorAdb.cliJars(host)) { "the distribution has no command" }
      val planned =
        plan(
          Place(
            java,
            cliJars,
            apk,
            jail.home,
            jail.tmp,
            jail.properties[SimulatorJvm.PROPERTY_PROXY_SOCKET],
          ),
        )
      val jailed =
        jail.wrap(
          planned.command,
          reads =
            setOfNotNull(SandboxPolicy.jdkOf(java), apk, AppSimulatorAdb.home(host)) +
              planned.reads,
          readAt = planned.readAt,
        )
      val process = host.processBuilder(jailed).redirectError(ProcessBuilder.Redirect.PIPE).start()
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
