package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.AndroidAllProvision
import ee.schimke.composeai.simulator.launch.AppDataArchive
import ee.schimke.composeai.simulator.launch.AppSimulatorAdb
import ee.schimke.composeai.simulator.launch.AppSimulatorAdbSession
import ee.schimke.composeai.simulator.launch.AppSimulatorAglose
import ee.schimke.composeai.simulator.launch.AppSimulatorApksim
import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import ee.schimke.composeai.simulator.launch.AppSimulatorDeviceSetup
import ee.schimke.composeai.simulator.launch.AppSimulatorHost
import ee.schimke.composeai.simulator.launch.AppSimulatorLaunch
import ee.schimke.composeai.simulator.launch.AppSimulatorLauncher
import ee.schimke.composeai.simulator.launch.AppSimulatorNetwork
import ee.schimke.composeai.simulator.launch.AppSimulatorPool
import ee.schimke.composeai.simulator.launch.AppSimulatorSandbox
import ee.schimke.composeai.simulator.launch.AppSimulatorSession
import ee.schimke.composeai.simulator.launch.GoogleFonts
import ee.schimke.composeai.simulator.launch.ProcessDeath
import ee.schimke.composeai.simulator.launch.RobolectricAndroidAll
import ee.schimke.composeai.simulator.launch.SimulatorJvm
import ee.schimke.composeai.simulator.launch.sandbox.HostApprovals
import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import java.io.File
import java.io.IOException
import java.nio.channels.SocketChannel
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** What one session asks the runtime to start. */
data class SimulatorLaunch(
  val sessionId: String,
  val mode: SimulatorMode,
  /** The registered APK for each of [mode]'s devices. */
  val apks: Map<SimulatorDevice, File>,
  /** Each device's app package, for restoring a hibernated session's activity. */
  val packages: Map<SimulatorDevice, String> = emptyMap(),
  val network: String,
  val launcher: Boolean,
  /**
   * The registered app's `allowHosts`: the hosts its jail's proxy lets it reach through the
   * runner's egress proxy. Empty leaves it on the runner's own network.
   */
  val allowHosts: Set<String> = emptySet(),
  /**
   * The registered app's `hostApproval`: hosts off [allowHosts] wait for an operator's answer
   * (`hosts`) instead of being refused.
   */
  val hostApproval: Boolean = false,
  /**
   * The registered app's `memoryMb` ([SimulatorAppConfig.memoryMb]): what each of its simulator
   * JVMs may use, MB. Null leaves the runner's default heap and the pool's measured charge.
   */
  val memoryMb: Int? = null,
  /** The registered app's `httpProxy` ([SimulatorAppConfig.httpProxy]), or null. */
  val httpProxy: String? = null,
  /** The registered app's `proxyCaPem` ([SimulatorAppConfig.proxyCaPem]), or null. */
  val proxyCaPem: String? = null,
  /** The registered app's `builtInFirebaseAuth` ([SimulatorAppConfig.builtInFirebaseAuth]). */
  val builtInFirebaseAuth: Boolean = true,
  /** Each device's display and API level, where the session asked for other than the defaults. */
  val setups: Map<SimulatorDevice, SimulatorDeviceSetup> = emptyMap(),
  /**
   * Devices of [apks] that start only when asked ([SimulatorProcess.startDevice]); paired with the
   * others from the start, so one started later joins them.
   */
  val deferred: Set<SimulatorDevice> = emptySet(),
  /**
   * Each device's app data to start from, an [AppDataArchive] zip: a session continued here from
   * another machine (the desktop window's "Continue in browser").
   */
  val restoreData: Map<SimulatorDevice, ByteArray> = emptyMap(),
  /**
   * What each simulator is set to before the app starts, as `--state` takes it
   * ([SimulatorFixture.LAUNCH_COMMANDS] only); null for none.
   */
  val launchState: JsonObject? = null,
  /**
   * An adb device instead of the app alone ([SimulatorProcess.connectAdb]): the app is installed
   * and its home screen shown. One device, in a jail ([SimulatorRuntime.adbUnavailableReason]).
   */
  val adb: Boolean = false,
  /**
   * What runs the app, one of [SimulatorRuntime.backends] by id; null for the simulator. One
   * device, with none of the app's `allowHosts` or state.
   */
  val backend: String? = null,
) {
  /** What the pool holds back for this launch at least, MB: [memoryMb] for each device. */
  val reservedMb: Long
    get() = (memoryMb ?: 0).toLong() * apks.size.coerceAtLeast(1)

  /** Each simulator JVM's `-Xmx` for [memoryMb], or null for the runner's default. */
  val maxHeap: String?
    get() = memoryMb?.let { SimulatorAppConfig.heapFor(it) }
}

/** A command the simulator answered with `ok: false`, or could not answer. */
class SimulatorCommandException(message: String) : RuntimeException(message)

/** One running simulator (or paired pair): a JSON-lines control channel. Thread-safe. */
interface SimulatorProcess : AutoCloseable {
  val alive: Boolean

  /**
   * Send [command] (`{"cmd":…, …}`) to [device] and wait for its answer.
   *
   * @return the response's `result`, or null when it has none.
   * @throws SimulatorCommandException on `ok: false`, a timeout, or the process ending.
   */
  fun command(
    device: SimulatorDevice,
    command: JsonObject,
    timeoutMillis: Long = 30_000,
  ): JsonElement?

  /** The last lines the process wrote to stderr, for an operator's diagnosis. */
  fun stderrTail(): List<String>

  /** Every OS process of this session (its simulator JVMs), for measuring it. */
  fun pids(): List<Long> = emptyList()

  /**
   * The session's memory and CPU, measured where its processes are: null to have the pool measure
   * [pids] itself. A runner in another process (another user, another machine) answers here, since
   * the pool cannot read its `/proc`.
   */
  fun sample(): ProcessMeter.Sample? = null

  /**
   * Why the process ended ([ProcessDeath]: a signal, the system's out-of-memory killer, an exit
   * status), once it has; null while it runs or where that is not known.
   */
  fun death(): ProcessDeath? = null

  /**
   * Freeze the whole process tree (`SIGSTOP`): an idle session then costs no CPU at all, keeps its
   * memory, and [resume]s to a frame in about 40 ms (measured; `docs/design/SIMULATOR.md`).
   */
  fun pause() {}

  fun resume() {}

  /**
   * Start [device], which the launch deferred ([SimulatorLaunch.deferred]); its `ready` event
   * follows. Nothing for a device already started. [setup], when given, replaces the launch's
   * [SimulatorLaunch.setups] entry for it.
   *
   * @throws SimulatorCommandException when it cannot start.
   */
  fun startDevice(device: SimulatorDevice, setup: SimulatorDeviceSetup? = null) {
    throw SimulatorCommandException("this simulator cannot start ${device.id} later")
  }

  /**
   * A new connection to the device's adb transport, for a launch with [SimulatorLaunch.adb]: raw
   * bytes, the caller's to close. It ends with the process.
   *
   * @throws SimulatorCommandException when the process is no adb device, or gives none.
   */
  fun connectAdb(): SocketChannel {
    throw SimulatorCommandException("this session is not an adb device")
  }
}

/**
 * How the server starts simulators. The production one is [LauncherSimulatorRuntime]; tests use a
 * fake.
 */
interface SimulatorRuntime : AutoCloseable {
  sealed interface Availability {
    data object Ready : Availability

    data class Unavailable(val code: String, val reason: String) : Availability
  }

  fun availability(): Availability

  /**
   * Start [launch]'s simulators and return at once; [onEvent] receives each unasked line (`ready`,
   * `activity`, …) with the device it came from, on a reader thread.
   */
  fun start(
    launch: SimulatorLaunch,
    onEvent: (SimulatorDevice, JsonObject) -> Unit,
  ): SimulatorProcess

  /**
   * The API levels a device may run here ([SimulatorDeviceSetup.sdk]); the first is what a session
   * that names none runs.
   */
  fun sdks(): List<Int> = listOf(AppSimulatorLaunch.DEFAULT_SDK)

  /**
   * Why a launch with [SimulatorLaunch.adb] cannot run here, in a few words; null when it can.
   * Asked once [availability] says the runtime is ready.
   */
  fun adbUnavailableReason(): String? = "this server's runner has no adb"

  /**
   * What else can run an app here ([SimulatorLaunch.backend]), whether or not it can now. Asked
   * once [availability] says the runtime is ready.
   */
  fun backends(): List<SimulatorBackendV1> = emptyList()

  /** Runtime fast-path and pool diagnostics for `/status` and `/status.json`. */
  fun runtimeStatus(): SimulatorRuntimeStatusV1? = null

  /** Host directories whose paths must never reach a client ([SimulatorControlPolicy.redact]). */
  fun hostRoots(): List<String> = emptyList()

  /**
   * Whether [apk] is already converted for this runtime's simulator, so a [start] from it skips
   * straight to booting. False when it cannot tell.
   */
  fun isPrepared(apk: File): Boolean = false

  /**
   * Convert [apk] now if it is not already ([SimulatorPrewarm]), blocking until it is: a session
   * that later starts from it then never converts. A runtime with nothing to convert does nothing.
   */
  fun prepare(apk: File) {}

  /** Ends what this runtime keeps running between sessions, such as prepared JVMs. */
  override fun close() {}

  companion object {
    const val UNAVAILABLE_SIMULATOR = "simulator_missing"
    const val UNAVAILABLE_ANDROID_SDK = "simulator_android_sdk_missing"
    const val UNAVAILABLE_JAVA = "simulator_java_unsupported"
  }
}

/**
 * Starts simulators in this server's own children through `android-simulator`'s
 * [AppSimulatorLauncher] (`ee.schimke.composeai:simulator-launch`): one simulator JVM per device,
 * and no CLI JVM between them, which costs about 85 MB a session. The launcher converts and caches
 * the APK by content, runs the phone and the watch of a pair over a Data Layer hub, and routes each
 * command by device; nothing of that is restated here.
 *
 * It runs from an `android-simulator` distribution ([home]: `simulator.home`, else
 * `ANDROID_SIMULATOR_HOME`, else the image's [DEFAULT_HOME]). Every child JVM — the APK converter
 * and each simulator — gets a **clean environment**, since the service's holds operator secrets and
 * the app can read its own, and with a [sandbox] runs in `simulator-launch`'s jail
 * ([AppSimulatorSandbox]): a converter writes only its entry in the converted-APK cache under
 * [stateDir], so a converted APK stays converted across sessions, and each simulator only its own
 * directory under the sandbox's work directory.
 */
class LauncherSimulatorRuntime(
  private val home: () -> File? = ::locateHome,
  private val androidSdk: () -> File? = ::locateAndroidSdk,
  private val javaHome: File = File(System.getProperty("java.home")),
  /** The simulators' state: the converted-APK cache, and the jails' work directories. */
  private val stateDir: File,
  /** The registry's root. */
  private val appsDir: File,
  /**
   * The jail every child JVM runs in; null runs them as they are, for a host that trusts its apps.
   */
  private val sandbox: AppSimulatorSandbox? = null,
  /**
   * Robolectric's provisioned `android-all` directory (an image bakes it in): a jail has no network
   * to fetch it. Null lets the launcher look where it does by default.
   */
  private val robolectricDepsDir: File? = null,
  /**
   * `SIM_HOST_NATIVES_DIR`: host builds of apps' native libraries, provisioned ahead of time
   * ([AppSimulatorHost.hostNativesDir]); a jail reads the ones its app needs, read-only. Null: an
   * app's native code does not load.
   */
  private val hostNativesDir: File? = null,
  /**
   * `SIM_FONTS_DIR`: the Google Fonts cache ([AppSimulatorHost.fonts]), filled on demand through
   * [egress] when it is set, else this runner's own network. Null: apps have no Google Fonts.
   */
  private val fontsDir: File? = null,
  /** Each simulator JVM's `-Xmx`; null lets the launcher choose (an eighth of the machine). */
  private val maxHeap: String? = null,
  /**
   * The APKs the converted-APK cache keeps: enough for every app and build [SimulatorPrewarm] keeps
   * warm, so they never evict one another.
   */
  private val cacheKeepApks: Int = DEFAULT_CACHE_KEEP_APKS,
  /** The converted-APK cache's cap, in bytes. */
  private val cacheMaxBytes: Long = DEFAULT_CACHE_MAX_BYTES,
  /**
   * An HTTP proxy's Unix socket (`SIM_EGRESS_PROXY`): an app with `allowHosts` reaches those hosts
   * through its jail's proxy and then this one, by name. A runner with no network of its own (the
   * guest VM) gets out only this way. Null: an app's `allowHosts` changes nothing.
   */
  private val egress: File? = null,
  /**
   * `SIM_DWF_RUNTIME_APK`: the DWF runtime a watch's Watch Face Format face runs on
   * ([AppSimulatorLaunch.dwfRuntime]). Converted in place of the face, which has no code.
   */
  private val dwfRuntime: File? = null,
  /**
   * `SIM_APKSIM_HOME`: an Android CLI's `$HOME` holding its apksim ([AppSimulatorHost.apksimHome]),
   * offered as a [backends] entry. Null offers none.
   */
  private val apksimHome: File? = null,
  /**
   * `SIM_AGLOSE_APKSIM`: an installed build of aglose's apksim ([AppSimulatorHost.agloseApksim]),
   * offered as a [backends] entry. Null offers none.
   */
  private val agloseApksim: File? = null,
  /** `SIM_LOCATION`: default startup location (`Mountain View`, `London`, `lat,lng`, or `none`). */
  private val defaultLocation: String? = null,
  /**
   * `SIM_POOL`: how many simulator JVMs to keep prepared for each device, before their app is known
   * ([AppSimulatorPool]); a session of one app on one of them starts on one, in about half the
   * time. Each waits at the default API level and [maxHeap], and holds about 250 MB.
   */
  private val poolSizes: Map<AppSimulatorDevice, Int> = emptyMap(),
  private val onLog: (String) -> Unit = { System.err.println(it) },
) : SimulatorRuntime {

  /** The pool, started once the simulator can run here ([availability]); null with none asked. */
  @Volatile private var started: AppSimulatorPool? = null
  @Volatile private var closed = false

  private fun pool(homeDir: File): AppSimulatorPool? {
    if (poolSizes.isEmpty() || closed) return null
    started?.let {
      return it
    }
    return synchronized(this) {
      if (closed) return null
      started
        ?: AppSimulatorPool(
            host(homeDir),
            poolSizes.mapKeys { (device, _) ->
              AppSimulatorPool.Key(device, AppSimulatorLaunch.DEFAULT_SDK, maxHeap = maxHeap)
            },
            onLog,
          )
          .start()
          .also {
            started = it
            onLog(
              "serve: keeping ${poolSizes.entries.joinToString { "${it.value} ${it.key.id}" }} JVM(s) prepared",
            )
          }
    }
  }

  /** How many prepared JVMs wait, by device. */
  fun pooled(): Map<AppSimulatorDevice, Int> =
    started?.idle()?.entries?.associate { (key, n) -> key.device to n }.orEmpty()

  override fun runtimeStatus(): SimulatorRuntimeStatusV1 {
    val homeDir = home()
    val javaFeature = javaFeatureVersion(javaHome)
    val aotFile =
      homeDir
        ?.let { dir -> javaFeature?.takeIf { it >= 24 }?.let { File(dir, "simulator-jdk$it.aot") } }
        ?.takeIf(File::isFile)
    val flatFile =
      homeDir
        ?.let { File(it, "android-all-flat-${AppSimulatorLaunch.DEFAULT_SDK}.jar") }
        ?.takeIf(File::isFile)
    val configuredDex =
      System.getProperty("composeai.simulator.dexTranslator")
        ?: System.getenv("ANDROID_SIMULATOR_DEX_TRANSLATOR")
    val dexTranslator =
      when {
        configuredDex.equals("apksim", ignoreCase = true) -> "apksim"
        configuredDex.equals("dex2jar", ignoreCase = true) -> "dex2jar"
        AppSimulatorLaunch.DEFAULT_SDK == 37 -> "apksim"
        else -> "dex2jar"
      }
    val poolStats = started?.stats()
    val poolStatus =
      if (poolSizes.isEmpty() && poolStats == null) null
      else
        SimulatorPoolStatusV1(
          configured = poolSizes.entries.associate { (d, n) -> d.id to n },
          idle =
            poolStats?.idle?.entries?.associate { (k, n) -> k.device.id to n }
              ?: poolSizes.keys.associate { it.id to 0 },
          hits = poolStats?.hits ?: 0L,
          misses = poolStats?.misses ?: 0L,
        )
    return SimulatorRuntimeStatusV1(
      javaVersion = javaFeature,
      dexTranslator = dexTranslator,
      aotCache = aotFile?.name,
      aotCacheBytes = aotFile?.length(),
      flatFramework = flatFile?.name,
      flatFrameworkBytes = flatFile?.length(),
      pool = poolStatus,
    )
  }

  /** Ends the prepared JVMs; none are prepared again. */
  override fun close() {
    synchronized(this) {
      closed = true
      started?.close()
      started = null
    }
  }

  /** The converted-APK cache: under [stateDir], the one path a jailed converter can write. */
  internal val cacheDir: File
    get() = File(stateDir, "converted")

  override fun availability(): SimulatorRuntime.Availability {
    val homeDir = home()
    if (homeDir == null || !homeDir.isDirectory) {
      return SimulatorRuntime.Availability.Unavailable(
        SimulatorRuntime.UNAVAILABLE_SIMULATOR,
        "the android-simulator distribution is not installed on this server (set simulator.home " +
          "to it, or \$${AppSimulatorLauncher.HOME_ENV})",
      )
    }
    if (androidSdk() == null) {
      return SimulatorRuntime.Availability.Unavailable(
        SimulatorRuntime.UNAVAILABLE_ANDROID_SDK,
        "the simulator needs an Android SDK platform (ANDROID_HOME or ANDROID_SDK_ROOT)",
      )
    }
    val feature = javaFeatureVersion(javaHome)
    if (feature != null && feature < MIN_JAVA) {
      return SimulatorRuntime.Availability.Unavailable(
        SimulatorRuntime.UNAVAILABLE_JAVA,
        "the simulator needs Java $MIN_JAVA+; ${javaHome.absolutePath} is Java $feature",
      )
    }
    AppSimulatorLauncher.unavailableReason(host(homeDir))?.let {
      return SimulatorRuntime.Availability.Unavailable(SimulatorRuntime.UNAVAILABLE_SIMULATOR, it)
    }
    // Unjailed, Robolectric downloads its own; a jail has no network to.
    if (sandbox != null && androidAllMissing(homeDir)) {
      return SimulatorRuntime.Availability.Unavailable(
        SimulatorRuntime.UNAVAILABLE_SIMULATOR,
        "Robolectric's android-all jar for API ${AppSimulatorLaunch.DEFAULT_SDK} is missing, and " +
          "a sandboxed simulator cannot download it (SIM_ROBOLECTRIC_DEPS_DIR)",
      )
    }
    // It can run: its prepared JVMs start now, ahead of the first session.
    runCatching { pool(homeDir) }.onFailure { onLog("serve: no prepared JVMs: ${it.message}") }
    return SimulatorRuntime.Availability.Ready
  }

  /** One cache, and one way out to fill it, for every simulator this runner starts. */
  private val fonts: GoogleFonts? by lazy {
    fontsDir?.let { dir ->
      GoogleFonts(dir, GoogleFonts.https(egress), log = { onLog("serve: $it") })
    }
  }

  override fun adbUnavailableReason(): String? {
    val homeDir = home() ?: return "the android-simulator distribution is not installed"
    return AppSimulatorAdb.unavailableReason(host(homeDir))
  }

  override fun backends(): List<SimulatorBackendV1> {
    if (apksimHome == null && agloseApksim == null) return emptyList()
    val host = home()?.let(::host)
    fun unavailable(reason: (AppSimulatorHost) -> String?): String? =
      if (host == null) "the android-simulator distribution is not installed" else reason(host)
    return buildList {
      if (agloseApksim != null) {
        add(
          SimulatorBackendV1(
            id = AppSimulatorAglose.ID,
            label = "apksim",
            summary =
              "aglose's apksim, on Android ${AppSimulatorAglose.SDK}'s framework" +
                if (host != null && AppSimulatorAglose.hasHomeScreen(host)) ""
                else ": no home screen",
            devices = AppSimulatorAglose.devices.map { it.serverDevice().id },
            sdk = AppSimulatorAglose.SDK,
            pairs = true,
            restores = true,
            formatFaces = dwfRuntime != null,
            unavailable = unavailable(AppSimulatorAglose::unavailableReason),
          ),
        )
      }
      if (apksimHome != null) {
        add(
          SimulatorBackendV1(
            id = AppSimulatorApksim.ID,
            label = "Android CLI (experimental)",
            summary =
              "Google's Android ${AppSimulatorApksim.SDK} framework, without the simulator's own " +
                "features: no sound, home screen or Google Play services",
            devices = AppSimulatorApksim.devices.map { it.serverDevice().id },
            sdk = AppSimulatorApksim.SDK,
            unavailable = unavailable(AppSimulatorApksim::unavailableReason),
          ),
        )
      }
    }
  }

  override fun hostRoots(): List<String> =
    listOfNotNull(
      apksimHome?.absolutePath,
      agloseApksim?.absolutePath,
      stateDir.absolutePath,
      appsDir.absolutePath,
      hostNativesDir?.absolutePath,
      fontsDir?.absolutePath,
      home()?.absolutePath,
      androidSdk()?.absolutePath,
      javaHome.absolutePath,
      System.getProperty("user.home"),
      System.getProperty("java.io.tmpdir"),
    )

  override fun start(
    launch: SimulatorLaunch,
    onEvent: (SimulatorDevice, JsonObject) -> Unit,
  ): SimulatorProcess {
    val homeDir = checkNotNull(home()) { "android-simulator not found" }
    stateDir.mkdirs()
    // The session's hosts decided while it runs (`hostApproval`), shared by its devices' jails: a
    // request is told as an event of the first device's, and `hosts` answers it.
    val asked = launch.apks.keys.first()
    val approvals =
      if (!launch.hostApproval || sandbox == null || egress == null) null
      else
        HostApprovals(
          onRequest = { request ->
            onLog("serve: simulator ${launch.sessionId}: asks for ${request.host}:${request.port}")
            runCatching { onEvent(asked, SimulatorHostApprovals.requestEvent(request)) }
          },
        )
    val host = host(homeDir, launchSandbox(launch, approvals))
    val apks = launch.apks.mapKeys { (device, _) -> device.launcherDevice() }
    // Refused before anything is converted or unpacked, so a refusal leaves nothing behind.
    val proxy = proxyProperties(launch)
    if (launch.backend != null) return startBackend(launch, host, apks, approvals, onEvent)
    if (launch.adb) return startAdb(launch, host, apks, approvals, onEvent)
    // The pool shows "converting" only while a conversion actually runs: a first conversion of a
    // build takes up to a minute, and [SimulatorPrewarm] has normally done it already, in which
    // case the cache answers at once and the session goes straight to booting.
    for ((device, given) in launch.apks) {
      if (device in launch.deferred) continue
      val apk = AppSimulatorLauncher.hostApk(given, dwfRuntime)
      if (!AppSimulatorLauncher.isPrepared(apk, host)) onEvent(device, CONVERSION_EVENT)
      AppSimulatorLauncher.prepare(apk, host)
    }
    onLog("serve: simulator ${launch.sessionId}: starting ${launch.mode.id}")
    return restoring(launch) { restored, restoreDir ->
      // The build is ready: what follows is the simulator's own JVM starting.
      for (device in launch.apks.keys - launch.deferred) onEvent(device, LAUNCHED_EVENT)
      val launchProperties = launchProperties(launch) + proxy
      val session =
        AppSimulatorLauncher.start(
          AppSimulatorLaunch(
            apks = apks,
            network = launch.network,
            launcher = launch.launcher,
            // The app's own memory, where its config asks for more than the runner's default.
            maxHeap = launch.maxHeap ?: maxHeap,
            properties = launchProperties,
            dwfRuntime = dwfRuntime,
            setups = launcherSetups(launch),
            deferred = launch.deferred.map { it.launcherDevice() }.toSet(),
            restoreData = restored,
          ),
          host,
          pool = runCatching { pool(homeDir) }.getOrNull(),
        ) { device, event ->
          runCatching { onEvent(device.serverDevice(), event) }
            .onFailure { onLog("serve: simulator event: $it") }
        }
      LauncherProcess(session, restoreDir, approvals)
    }
  }

  /**
   * [start] with the app data [launch] restores, unpacked where the jail may read it, and the
   * directory of it all, to be deleted with the session; null when there is none. A failed unpack
   * or launch leaves nothing behind: repeated bad resumes must not fill the disk.
   */
  private fun restoring(
    launch: SimulatorLaunch,
    start: (Map<AppSimulatorDevice, File>, File?) -> SimulatorProcess,
  ): SimulatorProcess {
    if (launch.restoreData.isEmpty()) return start(emptyMap(), null)
    val dir = File(stateDir, "restore/${launch.sessionId}")
    try {
      val restored =
        launch.restoreData.entries.associate { (device, zip) ->
          val into = File(dir, device.id)
          SandboxFiles.deleteTree(into)
          AppDataArchive.unzip(zip, into)
          device.launcherDevice() to into
        }
      return start(restored, dir)
    } catch (e: Throwable) {
      SandboxFiles.deleteTree(dir)
      throw e
    }
  }

  /**
   * [launch] as an adb device: `android-simulator --adb` in the jail, which converts the app itself
   * and shows its home screen, in place of a prepared JVM on the app.
   */
  private fun startAdb(
    launch: SimulatorLaunch,
    host: AppSimulatorHost,
    apks: Map<AppSimulatorDevice, File>,
    approvals: HostApprovals?,
    onEvent: (SimulatorDevice, JsonObject) -> Unit,
  ): SimulatorProcess {
    onLog("serve: simulator ${launch.sessionId}: starting ${launch.mode.id} as an adb device")
    launch.apks.keys.forEach { onEvent(it, LAUNCHED_EVENT) }
    val session =
      AppSimulatorAdb.start(
        AppSimulatorLaunch(
          apks = apks,
          network = launch.network,
          maxHeap = launch.maxHeap ?: maxHeap,
          properties = launchProperties(launch),
          setups = launcherSetups(launch),
        ),
        host,
      ) { device, event ->
        runCatching { onEvent(device.serverDevice(), event) }
          .onFailure { onLog("serve: simulator event: $it") }
      }
    return LauncherProcess(session, approvals = approvals)
  }

  /** [launch] on its [SimulatorLaunch.backend]: nothing to convert, and no prepared JVM to use. */
  private fun startBackend(
    launch: SimulatorLaunch,
    host: AppSimulatorHost,
    apks: Map<AppSimulatorDevice, File>,
    approvals: HostApprovals?,
    onEvent: (SimulatorDevice, JsonObject) -> Unit,
  ): SimulatorProcess {
    val start =
      when (launch.backend) {
        AppSimulatorAglose.ID -> AppSimulatorAglose::start
        AppSimulatorApksim.ID -> AppSimulatorApksim::start
        else -> throw IllegalArgumentException("no backend ${launch.backend}")
      }
    onLog("serve: simulator ${launch.sessionId}: starting ${launch.mode.id} on ${launch.backend}")
    (launch.apks.keys - launch.deferred).forEach { onEvent(it, LAUNCHED_EVENT) }
    return restoring(launch) { restored, restoreDir ->
      val session =
        start(
          AppSimulatorLaunch(
            apks = apks,
            setups = launcherSetups(launch),
            network = launch.network,
            launcher = launch.launcher,
            state = launch.launchState,
            dwfRuntime = dwfRuntime,
            deferred = launch.deferred.map { it.launcherDevice() }.toSet(),
            restoreData = restored,
          ),
          host,
        ) { device, event ->
          runCatching { onEvent(device.serverDevice(), event) }
            .onFailure { onLog("serve: simulator event: $it") }
        }
      LauncherProcess(session, restoreDir, approvals)
    }
  }

  private fun launchProperties(launch: SimulatorLaunch): Map<String, String> =
    defaultLocation?.let { mapOf(SimulatorJvm.PROPERTY_LOCATION to it) }.orEmpty() +
      firebaseProperties(launch) +
      launch.launchState?.let { mapOf(SimulatorJvm.PROPERTY_STATE to it.toString()) }.orEmpty()

  /**
   * Every device's setup, asked for or not: one that names no display gets its device's default
   * (the large phone), not the launcher's own.
   */
  private fun launcherSetups(
    launch: SimulatorLaunch,
  ): Map<AppSimulatorDevice, AppSimulatorDeviceSetup> =
    (launch.apks.keys + launch.setups.keys)
      .mapNotNull { device ->
        (launch.setups[device] ?: SimulatorDeviceSetup()).launcherSetup(device)?.let {
          device.launcherDevice() to it
        }
      }
      .toMap()

  /**
   * The app's `httpProxy` and its CA, as the simulator JVM's properties; the CA written where the
   * JVM reads it, named by its content (a public certificate, kept for the next session). A jailed
   * app has no route to an arbitrary proxy: refused.
   */
  internal fun proxyProperties(launch: SimulatorLaunch): Map<String, String> {
    if (launch.httpProxy == null && launch.proxyCaPem == null) return emptyMap()
    check(sandbox == null) {
      "httpProxy needs a runner without a jail (SIM_SANDBOX=none): a jailed app reaches only its " +
        "jail's proxy"
    }
    val ca =
      launch.proxyCaPem?.let { pem ->
        val sha =
          java.security.MessageDigest.getInstance("SHA-256").digest(pem.toByteArray()).joinToString(
            "",
          ) {
            "%02x".format(it)
          }
        File(stateDir, "proxy-ca/$sha.pem").apply {
          if (!isFile) {
            parentFile.mkdirs()
            writeText(pem)
          }
        }
      }
    return SimulatorJvm.httpProxyProperties(launch.httpProxy, listOfNotNull(ca))
  }

  /** The app's `builtInFirebaseAuth`, as the simulator JVM's properties: on is its default. */
  internal fun firebaseProperties(launch: SimulatorLaunch): Map<String, String> =
    if (launch.builtInFirebaseAuth) {
      emptyMap()
    } else {
      mapOf(SimulatorJvm.PROPERTY_FIREBASE_EMULATORS to "auth=none")
    }

  /** What [sdks] found: the provisioned levels do not change while the server runs. */
  @Volatile private var levels: List<Int>? = null

  /**
   * Whether the default level's `android-all` is nowhere a jailed simulator is given it. False for
   * a distribution whose Robolectric cannot be asked; asked again until the jar is there.
   */
  private fun androidAllMissing(homeDir: File): Boolean {
    if (androidAllSeen) return false
    val jars =
      File(homeDir, "lib-robolectric").listFiles { f -> f.name.endsWith(".jar") }.orEmpty().toList()
    val name = RobolectricAndroidAll.fileName(jars, AppSimulatorLaunch.DEFAULT_SDK) ?: return false
    val dir = robolectricDepsDir ?: AndroidAllProvision.defaultDir()
    androidAllSeen = File(dir, name).isFile
    return !androidAllSeen
  }

  @Volatile private var androidAllSeen = false

  override fun sdks(): List<Int> = levels ?: findSdks().also { if (home() != null) levels = it }

  private fun findSdks(): List<Int> {
    val homeDir = home() ?: return super.sdks()
    val levels = runCatching { AppSimulatorLauncher.availableSdks(host(homeDir)) }.getOrNull()
    // The default first: what a session that names no level runs.
    return listOf(AppSimulatorLaunch.DEFAULT_SDK) +
      levels.orEmpty().filter { it != AppSimulatorLaunch.DEFAULT_SDK }.sortedDescending()
  }

  override fun isPrepared(apk: File): Boolean {
    val homeDir = home() ?: return false
    return runCatching {
        AppSimulatorLauncher.isPrepared(
          AppSimulatorLauncher.hostApk(apk, dwfRuntime),
          host(homeDir),
        )
      }
      .getOrDefault(false)
  }

  override fun prepare(apk: File) {
    val homeDir = checkNotNull(home()) { "android-simulator not found" }
    stateDir.mkdirs()
    // In the runner's own jail: a converter needs no network, whatever the app's allowHosts.
    AppSimulatorLauncher.prepare(AppSimulatorLauncher.hostApk(apk, dwfRuntime), host(homeDir))
  }

  /**
   * The jail for [launch]: the runner's own, or, for an app with `allowHosts` on a runner with an
   * [egress] proxy, the same jail whose proxy reaches exactly those hosts, through it.
   */
  internal fun launchSandbox(
    launch: SimulatorLaunch,
    approvals: HostApprovals? = null,
  ): AppSimulatorSandbox? {
    val base = sandbox ?: return null
    if (launch.allowHosts.isEmpty() && approvals == null) return base
    val upstream =
      egress
        ?: run {
          onLog(
            "serve: simulator ${launch.sessionId}: allowHosts set but no SIM_EGRESS_PROXY; " +
              "the app keeps the runner's network",
          )
          return base
        }
    return AppSimulatorSandbox(
      base.sandbox,
      base.workDir,
      AppSimulatorNetwork.Proxy(
        allowHosts = launch.allowHosts,
        onRefused = { onLog("serve: simulator ${launch.sessionId}: refused $it") },
        // Asking, an empty list means every public host may be asked for, none reached unasked.
        anyHost = approvals != null && launch.allowHosts.isEmpty(),
        upstream = upstream,
        approvals = approvals,
      ),
      base.read,
      base.environment,
    )
  }

  /**
   * How every child JVM starts: [stateDir], a clean environment, and the jail when there is one.
   */
  internal fun host(homeDir: File, sandbox: AppSimulatorSandbox? = this.sandbox): AppSimulatorHost {
    val sdk = androidSdk()
    return AppSimulatorHost(
        home = homeDir,
        java = javaHome,
        cacheDir = cacheDir,
        robolectricDepsDir = robolectricDepsDir,
        processBuilder = { command ->
          ProcessBuilder(command).directory(stateDir).also {
            val env = it.environment()
            env.clear()
            env.putAll(environment(sdk))
          }
        },
        sandbox = sandbox,
      )
      .also {
        it.cacheKeepApks = cacheKeepApks
        it.cacheMaxBytes = cacheMaxBytes
        it.hostNativesDir = hostNativesDir?.takeIf(File::isDirectory)
        it.fonts = fonts
        it.apksimHome = apksimHome
        it.agloseApksim = agloseApksim
      }
  }

  /**
   * Everything a simulator's JVM sees of an environment: no tokens, no secrets. A jail passes on
   * only what its policy keeps of it, and sets its own `HOME`, `user.home` and temporary directory.
   */
  internal fun environment(sdk: File?): Map<String, String> {
    val env =
      linkedMapOf(
        "PATH" to "${File(javaHome, "bin").absolutePath}:/usr/local/bin:/usr/bin:/bin",
        "HOME" to System.getProperty("user.home"),
        "LANG" to "C.UTF-8",
        "TZ" to (System.getenv("TZ") ?: "UTC"),
        "JAVA_HOME" to javaHome.absolutePath,
      )
    sdk?.let {
      env["ANDROID_HOME"] = it.absolutePath
      env["ANDROID_SDK_ROOT"] = it.absolutePath
    }
    return env
  }

  /** An [AppSimulatorSession] as the pool's [SimulatorProcess]. */
  private class LauncherProcess(
    private val session: AppSimulatorSession,
    /** Handed-over app data the session started from, deleted with it. */
    private val restoreDir: File? = null,
    /** The session's hosts (`hostApproval`); null when its app does not ask. */
    private val approvals: HostApprovals? = null,
  ) : SimulatorProcess {
    override val alive: Boolean
      get() = session.alive

    override fun command(
      device: SimulatorDevice,
      command: JsonObject,
      timeoutMillis: Long,
    ): JsonElement? =
      try {
        // The jail's proxy answers this one, not the app.
        if ((command["cmd"] as? JsonPrimitive)?.content == SimulatorHostApprovals.COMMAND) {
          SimulatorHostApprovals.command(
            approvals
              ?: throw SimulatorCommandException(
                "this session's app does not ask about hosts (its config's hostApproval is off)",
              ),
            command,
          )
        } else session.command(device.launcherDevice(), command, timeoutMillis)
      } catch (e: IllegalStateException) {
        throw SimulatorCommandException(e.message ?: "$e")
      } catch (e: IllegalArgumentException) {
        throw SimulatorCommandException(e.message ?: "$e")
      }

    override fun stderrTail(): List<String> =
      session.devices.flatMap { device ->
        session.stderrTail(device).let { lines ->
          if (session.devices.size > 1) lines.map { "[${device.id}] $it" } else lines
        }
      }

    override fun pids(): List<Long> = session.pids()

    override fun death(): ProcessDeath? = session.death()

    override fun pause() = session.pause()

    override fun resume() = session.resume()

    override fun startDevice(device: SimulatorDevice, setup: SimulatorDeviceSetup?) =
      try {
        session.startDevice(
          device.launcherDevice(),
          setup?.let { it.launcherSetup(device) ?: AppSimulatorDeviceSetup() },
        )
      } catch (e: IllegalStateException) {
        throw SimulatorCommandException(e.message ?: "$e")
      } catch (e: IllegalArgumentException) {
        throw SimulatorCommandException(e.message ?: "$e")
      }

    override fun connectAdb(): SocketChannel =
      try {
        (session as? AppSimulatorAdbSession)?.connectAdb() ?: super.connectAdb()
      } catch (e: IOException) {
        throw SimulatorCommandException(e.message ?: "$e")
      }

    override fun close() {
      session.close()
      restoreDir?.let(SandboxFiles::deleteTree)
    }
  }

  companion object {
    const val MIN_JAVA = AppSimulatorLauncher.MIN_JAVA

    /** Room for every registered app and live build on a typical host, both devices each. */
    const val DEFAULT_CACHE_KEEP_APKS = 64

    /** A converted jar is about as large as its APK's dex: tens of MB for a real app. */
    const val DEFAULT_CACHE_MAX_BYTES: Long = 8L shl 30

    private val CONVERSION_EVENT = JsonObject(mapOf("event" to JsonPrimitive("conversion")))

    /** A `startup` mark of the runtime's own: the simulator's JVM is being started. */
    private val LAUNCHED_EVENT =
      JsonObject(
        mapOf("event" to JsonPrimitive("startup"), "phase" to JsonPrimitive("launched")),
      )

    /** Where the image installs the `android-simulator` distribution. */
    val DEFAULT_HOME = File("/opt/android-simulator")

    /**
     * `-Dcomposeai.serve.simulatorHome`, else `$ANDROID_SIMULATOR_HOME`, else the directory over
     * `$COMPOSE_PREVIEW_SIMULATOR`'s `bin/`, else [DEFAULT_HOME] when installed.
     */
    fun locateHome(
      env: (String) -> String? = System::getenv,
      sysProp: (String) -> String? = System::getProperty,
    ): File? {
      sysProp("composeai.serve.simulatorHome")
        ?.takeIf { it.isNotBlank() }
        ?.let {
          return File(it)
        }
      env(AppSimulatorLauncher.HOME_ENV)
        ?.takeIf { it.isNotBlank() }
        ?.let {
          return File(it)
        }
      env(AppSimulatorLauncher.BINARY_ENV)
        ?.takeIf { it.isNotBlank() }
        ?.let {
          return File(it).absoluteFile.parentFile?.parentFile
        }
      return DEFAULT_HOME.takeIf { it.isDirectory }
    }

    /** The feature version a JDK's `release` file names (`JAVA_VERSION="21.0.2"`), or null. */
    internal fun javaFeatureVersion(javaHome: File): Int? = runCatching {
      File(javaHome, "release")
        .readLines()
        .firstOrNull { it.startsWith("JAVA_VERSION=") }
        ?.substringAfter('=')
        ?.trim('"')
        ?.split('.', '-', '+')
        ?.first()
        ?.toInt()
    }
      .getOrNull()

    fun locateAndroidSdk(env: (String) -> String? = System::getenv): File? =
      listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")
        .mapNotNull { env(it)?.takeIf(String::isNotBlank)?.let(::File) }
        .firstOrNull { File(it, "platforms").isDirectory }
  }
}

internal fun SimulatorDevice.launcherDevice(): AppSimulatorDevice =
  when (this) {
    SimulatorDevice.PHONE -> AppSimulatorDevice.PHONE
    SimulatorDevice.WATCH -> AppSimulatorDevice.WATCH
    SimulatorDevice.TV -> AppSimulatorDevice.TV
    SimulatorDevice.GLIMMER -> AppSimulatorDevice.GLIMMER
    SimulatorDevice.XR -> AppSimulatorDevice.XR
    SimulatorDevice.QUEST -> AppSimulatorDevice.QUEST
    SimulatorDevice.CAR -> AppSimulatorDevice.CAR
  }

internal fun AppSimulatorDevice.serverDevice(): SimulatorDevice =
  when (this) {
    AppSimulatorDevice.PHONE -> SimulatorDevice.PHONE
    AppSimulatorDevice.WATCH -> SimulatorDevice.WATCH
    AppSimulatorDevice.TV -> SimulatorDevice.TV
    AppSimulatorDevice.GLIMMER -> SimulatorDevice.GLIMMER
    AppSimulatorDevice.XR -> SimulatorDevice.XR
    AppSimulatorDevice.QUEST -> SimulatorDevice.QUEST
    AppSimulatorDevice.CAR -> SimulatorDevice.CAR
  }
