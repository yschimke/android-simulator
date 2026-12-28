package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import ee.schimke.composeai.simulator.launch.sandbox.Seatbelt
import java.io.Closeable
import java.io.File
import java.io.IOException
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.serialization.json.JsonObject

/** A session that is an adb device: everything another session is, and its adb transport. */
public interface AppSimulatorAdbSession : AppSimulatorSession {
  /**
   * A new connection to the device's adb transport, as a host's adb server makes to an emulator's
   * port 5555: the caller speaks the adb protocol on it, and closes it.
   *
   * @throws IOException when the device gives none within [timeoutMillis].
   */
  public fun connectAdb(timeoutMillis: Long = 10_000): SocketChannel
}

/**
 * One app on one device that adb can be connected to, in a jail: `android-simulator --adb`, whole,
 * in place of the simulator's JVM. It answers the same control channel, so a host drives and shows
 * it as any session, and what adb installs, pushes and runs stays in the jail with the app.
 *
 * The jail has a network of its own, which the host cannot reach into, and the host never opens a
 * path the jail could have changed. So the device calls out: the host listens on a Unix socket in a
 * directory of its own, bound into the jail read-only, and the device keeps one spare connection
 * there for the next [AppSimulatorAdbSession.connectAdb].
 */
public object AppSimulatorAdb {
  /** The system property naming the socket a device keeps its spare adb connection on. */
  public const val PROPERTY_TUNNEL: String = "composeai.simulator.adbTunnel"

  /** The CLI's entry point, run in the jail. */
  internal const val MAIN_CLASS = "ee.schimke.composeai.cli.simulator.SimulatorMainKt"

  /** The CLI's own heap: it relays, and reads the APKs adb installs; the app has its own JVM. */
  private const val DEVICE_HEAP = "512m"

  /** Null when [host] can start adb devices; otherwise why not, in a few words. */
  public fun unavailableReason(host: AppSimulatorHost): String? =
    when {
      host.sandbox == null -> "adb runs commands and code, so it needs a sandbox"
      // It has no network of its own: the device may not bind its emulator ports there, and if it
      // could, they would be on the host's loopback.
      host.sandbox?.sandbox is Seatbelt -> "adb needs a sandbox with its own network, not Seatbelt"
      cliJars(host) == null -> "the android-simulator distribution has no command (`lib/`)"
      else -> AppSimulatorLauncher.unavailableReason(host)
    }

  /**
   * Starts [launch]'s one app as an adb device; [onEvent] as [AppSimulatorLauncher.start]'s. The
   * app is installed, not started: `am start` does that, as on a device.
   *
   * @throws IllegalArgumentException when [launch] is more than one app on one device.
   * @throws IllegalStateException when [unavailableReason] says why.
   */
  public fun start(
    launch: AppSimulatorLaunch,
    host: AppSimulatorHost,
    onEvent: (AppSimulatorDevice, JsonObject) -> Unit = { _, _ -> },
  ): AppSimulatorAdbSession {
    require(launch.apks.size == 1 && launch.installs.values.all { it.isEmpty() }) {
      "an adb session is one app on one device"
    }
    require(launch.deferred.isEmpty() && launch.restoreData.isEmpty() && launch.plugins.isEmpty()) {
      "an adb session starts at once, afresh and without plugins"
    }
    unavailableReason(host)?.let { throw IllegalStateException(it) }
    val sandbox = checkNotNull(host.sandbox)
    sandbox.unavailableReason()?.let {
      throw IllegalStateException("the simulator's sandbox cannot run here: $it")
    }
    val (environment, reason) = AppSimulatorLauncher.resolveEnvironment(host = host)
    checkNotNull(environment) { reason ?: "the simulator is unavailable" }
    val (device, given) = launch.apks.entries.first()
    val apk = given.absoluteFile
    val app = AppSimulatorApp(device, ApkPackage.name(apk) ?: apk.nameWithoutExtension)
    AndroidNames.requireValid(apk, ApkPackage.name(apk), ApkPackage.processes(apk))
    val tunnel = AdbTunnel(sandbox.workDir)
    try {
      val session =
        AppSimulatorLauncher.Session(
          apps = listOf(app),
          launched = listOf(app),
          launchApp = { startDevice(it, apk, launch, host, environment, tunnel) },
          buses = emptyMap(),
          hubs = emptyList(),
          sdcards = emptyList(),
          held = listOf(tunnel),
          onEvent = { from, event -> if (host.fonts?.onEvent(event) != true) onEvent(from, event) },
          closedFlag = java.util.concurrent.atomic.AtomicBoolean(false),
          // What adb installed and pushed is gone with the device: it does not come back empty.
          maxStarts = 1,
        )
      try {
        session.ensure(app)
      } catch (e: Throwable) {
        session.close()
        throw e
      }
      return AdbSession(session, tunnel)
    } catch (e: Throwable) {
      tunnel.close()
      throw e
    }
  }

  private fun startDevice(
    app: AppSimulatorApp,
    apk: File,
    launch: AppSimulatorLaunch,
    host: AppSimulatorHost,
    environment: AppSimulatorLauncher.Environment,
    tunnel: AdbTunnel,
  ): AppSimulatorLauncher.DeviceProcess {
    val sandbox = checkNotNull(host.sandbox)
    val sdk = launch.sdkOf(app.device)
    val robolectric = AppSimulatorLauncher.robolectricProperties(environment, host, sdk)
    val depsDir = robolectric["robolectric.dependency.dir"]?.let(::File)
    val mavenDir = if (depsDir == null) AppSimulatorLauncher.robolectricMavenDir() else null
    val nativesDir = host.hostNativesDir?.absoluteFile
    val jail = sandbox.simulator()
    try {
      val command =
        command(
          environment = environment,
          cliJars = checkNotNull(cliJars(host)) { "the distribution has no command" },
          launch = launch,
          device = app.device,
          apk = apk,
          tunnel = tunnel.socket,
          depsDir = depsDir,
          nativesDir = nativesDir,
          properties =
            jail.properties +
              (mavenDir?.let {
                mapOf(
                  AppSimulatorLauncher.MAVEN_REPO_PROPERTY to
                    AppSimulatorLauncher.mavenRepository(it).path,
                )
              } ?: emptyMap()) +
              (host.fonts?.let { mapOf(GoogleFonts.PROPERTY to it.dir.absolutePath) }
                ?: emptyMap()) +
              BionicRuntime.forSdk(environment.bionicRuntimeJars, sdk)
                ?.let {
                  mapOf(BionicRuntime.PROPERTY to it.absolutePath)
                }
                .orEmpty() +
              launch.properties,
        )
      val jailed =
        jail.wrap(
          command,
          reads =
            setOfNotNull(
              SandboxPolicy.jdkOf(environment.java),
              apk,
              home(host),
              environment.androidJar.parentFile,
              depsDir,
              mavenDir,
              nativesDir,
            ) + environment.bionicRuntimeJars + AppSimulatorLauncher.fontReads(host),
          sockets = setOf(tunnel.socket),
        )
      val process = host.processBuilder(jailed).redirectError(ProcessBuilder.Redirect.PIPE).start()
      return AppSimulatorLauncher.DeviceProcess(app, process, jail)
    } catch (e: Throwable) {
      runCatching { jail.close() }
      throw e
    }
  }

  /**
   * The device's command line. Its variables are set by `env` in the jail, since a sandbox passes
   * on only those every simulator needs ([SandboxPolicy.keepsVariable]). Pure, for tests.
   */
  internal fun command(
    environment: AppSimulatorLauncher.Environment,
    cliJars: List<File>,
    launch: AppSimulatorLaunch,
    device: AppSimulatorDevice,
    apk: File,
    tunnel: File,
    depsDir: File?,
    nativesDir: File?,
    properties: Map<String, String>,
  ): List<String> = buildList {
    val setup = launch.setups[device]
    add("/usr/bin/env")
    // <sdk>/platforms/android-NN/android.jar
    add("ANDROID_HOME=${environment.androidJar.parentFile.parentFile.parentFile.path}")
    depsDir?.let { add("COMPOSE_PREVIEW_ROBOLECTRIC_DEPS_DIR=${it.path}") }
    nativesDir?.let { add("COMPOSE_PREVIEW_HOST_NATIVES_DIR=${it.path}") }
    add(environment.java.path)
    add("-Xmx$DEVICE_HEAP")
    add("-Djava.awt.headless=true")
    for (name in listOf("java.io.tmpdir", "user.home", AppSimulatorLauncher.MAVEN_REPO_PROPERTY)) {
      properties[name]?.let { add("-D$name=$it") }
    }
    add("-D$PROPERTY_TUNNEL=${tunnel.path}")
    add("-cp")
    add(cliJars.joinToString(File.pathSeparator) { it.path })
    add(MAIN_CLASS)
    addAll(listOf("--adb", apk.path, "--headless", "--control", "stdio"))
    addAll(listOf("--form-factor", device.formFactor, "--sdk", "${launch.sdkOf(device)}"))
    val preset = setup?.preset
    if (preset != null) addAll(listOf("--device", preset))
    else addAll(listOf("--qualifiers", setup?.qualifiers ?: device.qualifiers))
    launch.network?.let { addAll(listOf("--network", it)) }
    launch.webview?.let { addAll(listOf("--webview", it)) }
    launch.maxHeap?.let { addAll(listOf("--max-heap", it)) }
    properties.forEach { (name, value) -> addAll(listOf("--jvm-opt", "-D$name=$value")) }
  }

  internal fun home(host: AppSimulatorHost): File? =
    (host.home ?: AppSimulatorLauncher.distribution())?.absoluteFile

  /** The CLI's jars in the distribution, or null when it holds none (a jars-only install). */
  internal fun cliJars(host: AppSimulatorHost): List<File>? =
    home(host)
      ?.resolve("lib")
      ?.listFiles { file -> file.name.endsWith(".jar") }
      ?.sorted()
      ?.takeIf { it.isNotEmpty() }

  private class AdbSession(
    private val session: AppSimulatorLauncher.Session,
    private val tunnel: AdbTunnel,
  ) : AppSimulatorAdbSession, AppSimulatorSession by session {
    override fun connectAdb(timeoutMillis: Long): SocketChannel = tunnel.connect(timeoutMillis)
  }
}

/**
 * The host's end of a jailed device's adb: a Unix socket in a directory of its own, beside the
 * jails under [workDir] and written by none of them, and the connections the device has made to it
 * that nobody has taken yet.
 *
 * What connects is whatever runs in the jail, the app included: a taken connection is that device's
 * word and nothing more, and [MAX_SPARES] bounds how many wait.
 */
internal class AdbTunnel(workDir: File) : Closeable {
  private val dir: File =
    workDir.absoluteFile.also(File::mkdirs).let {
      Files.createTempDirectory(it.toPath(), "a-").toFile()
    }
  val socket: File = File(dir, "adb.sock")
  private val spares = LinkedBlockingQueue<SocketChannel>(MAX_SPARES)
  private val server: ServerSocketChannel
  @Volatile private var closed = false

  init {
    val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    try {
      channel.bind(UnixDomainSocketAddress.of(socket.toPath()), MAX_SPARES)
    } catch (e: Throwable) {
      runCatching { channel.close() }
      runCatching { SandboxFiles.deleteTree(dir) }
      throw e
    }
    server = channel
    Thread({ accept() }, "app-simulator-adb-accept").apply {
      isDaemon = true
      start()
    }
  }

  private fun accept() {
    while (!closed) {
      val spare = runCatching { server.accept() }.getOrNull() ?: break
      if (!spares.offer(spare)) runCatching { spare.close() }
      // [close] may have emptied the queue between the accept and the offer.
      if (closed) dropSpares()
    }
  }

  fun connect(timeoutMillis: Long): SocketChannel {
    if (closed) throw IOException("the device has ended")
    val spare =
      spares.poll(timeoutMillis, TimeUnit.MILLISECONDS)
        ?: throw IOException("the device's adb did not answer in $timeoutMillis ms")
    if (closed) {
      runCatching { spare.close() }
      throw IOException("the device has ended")
    }
    return spare
  }

  override fun close() {
    closed = true
    runCatching { server.close() }
    dropSpares()
    runCatching { SandboxFiles.deleteTree(dir) }
  }

  private fun dropSpares() {
    generateSequence { spares.poll() }.forEach { runCatching { it.close() } }
  }

  private companion object {
    /** The device keeps one spare, and makes the next as soon as one is used. */
    const val MAX_SPARES = 2
  }
}
