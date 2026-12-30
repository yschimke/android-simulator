package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.io.composeAiCacheDir
import ee.schimke.composeai.simulator.launch.sandbox.SandboxFiles
import ee.schimke.composeai.simulator.launch.sandbox.SandboxPolicy
import java.io.BufferedWriter
import java.io.Closeable
import java.io.File
import java.io.OutputStreamWriter
import java.nio.charset.StandardCharsets
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import java.util.zip.ZipFile
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject

/** A device of an [AppSimulatorSession]: its form factor and display. */
public enum class AppSimulatorDevice(
  /** The control channel's and `compose-preview android-simulator --pair`'s name for it. */
  public val id: String,
  /** `composeai.simulator.formFactor`. */
  public val formFactor: String,
  /** The display, as Robolectric qualifiers (the CLI's defaults for the form factor). */
  public val qualifiers: String,
) {
  PHONE("phone", "phone", "w360dp-h640dp-hdpi"),
  WATCH("watch", "wear", "w227dp-h227dp-round-watch-xhdpi"),
  TV("tv", "tv", "w960dp-h540dp-large-land-television-xhdpi-dpad"),
  GLIMMER("glimmer", "glimmer", "w450dp-h394dp-small-land-night-mdpi-finger-dpad"),
  XR("xr", "xr", "w1024dp-h640dp-large-land-night-xhdpi"),
  QUEST("quest", "quest", "w1024dp-h640dp-large-land-night-xhdpi"),
  CAR("car", "car", "w1024dp-h768dp-land-car-mdpi"),
}

/**
 * How one device of a launch differs from its form factor's defaults: its API level and its
 * display. Null keeps the launch's [AppSimulatorLaunch.sdk] and the form factor's
 * [AppSimulatorDevice.qualifiers].
 */
public data class AppSimulatorDeviceSetup(
  /** The device's API level, at least [AppSimulatorLaunch.MIN_SDK]; null is the launch's. */
  public val sdk: Int? = null,
  /** The display as Robolectric qualifiers (`w192dp-h192dp-round-watch-xhdpi`). */
  public val qualifiers: String? = null,
  /**
   * A display preset the simulator knows (`--device`: `phone`, `foldable`, `foldable-folded`,
   * `tablet`): its size and, for a foldable, its fold. It wins over [qualifiers].
   */
  public val preset: String? = null,
) {
  init {
    require(sdk == null || sdk >= AppSimulatorLaunch.MIN_SDK) {
      "sdk is at least ${AppSimulatorLaunch.MIN_SDK}, not $sdk"
    }
    require(qualifiers == null || QUALIFIERS.matches(qualifiers)) { "bad qualifiers $qualifiers" }
    require(preset == null || preset in PRESETS) {
      "preset is ${PRESETS.joinToString(", ")}, not $preset"
    }
  }

  public companion object {
    /** The presets the simulator's `DisplayGeometry` knows. */
    public val PRESETS: List<String> =
      listOf("phone", "foldable", "foldable-folded", "tablet", "desktop")

    /** Qualifiers reach a JVM's command line: dash-separated words only. */
    private val QUALIFIERS = Regex("[a-z0-9]+(-[a-z0-9]+)*")
  }
}

/**
 * What to run: one app on a phone or a watch, or both, paired over the simulated Wearable Data
 * Layer (as `compose-preview android-simulator phone.apk --pair watch.apk`). The Data Layer
 * delivers only between apps of the same package, as on devices.
 */
public data class AppSimulatorLaunch(
  /** The APK for each device to run: one entry, or [AppSimulatorDevice.PHONE] and `WATCH` both. */
  public val apks: Map<AppSimulatorDevice, File>,
  /**
   * `--network`: `wifi`, `cellular`, `ethernet`, `vpn`, `captive`, `bluetooth` or `offline`; null
   * is wifi. A paired watch is on `wear`: Bluetooth through its phone, else its own Wi-Fi
   * ([SimulatorJvm.pairedWatchNetwork]).
   */
  public val network: String? = null,
  /** `--launcher`: a home screen (phone) or the watch face and system UI (watch) under the app. */
  public val launcher: Boolean = false,
  /** Each simulator JVM's `-Xmx`; null is [SimulatorJvm.defaultMaxHeap]. */
  public val maxHeap: String? = null,
  /** The Android API level simulated. */
  public val sdk: Int = DEFAULT_SDK,
  /** More system properties for every simulator JVM, after the launcher's own. */
  public val properties: Map<String, String> = emptyMap(),
  /**
   * More apps installed beside each device's [apks] entry, as `android-simulator <app.apk>
   * --install <other.apk>`: a bundle. Each runs in a simulator JVM of its own, as each app runs in
   * a process of its own; the apps of a device share a device bus, see each other in
   * `PackageManager`, start each other's activities, and share `/sdcard`. The [apks] entry is on
   * screen; the others start in the background without an activity, and come on screen when started
   * (their icon on the home screen, an intent, or the `foreground` command).
   */
  public val installs: Map<AppSimulatorDevice, List<File>> = emptyMap(),
  /**
   * Start [installs] only when needed, as `--apps` does, rather than all at launch: an installed
   * app costs no JVM until it is opened (a launcher's tap, `startActivity` of one of its
   * activities, `foreground`), called into (a bind or `startService` of its service, its content
   * provider, a broadcast naming it), or named by [AppSimulatorSession.command]. The device's bus
   * holds a call into it until it has started. An app that exits starts again the next time it is
   * needed. Until an app has run, a launcher shows its activity's name and the default icon.
   */
  public val lazyInstalls: Boolean = false,
  /**
   * Run all of an app's components in its one JVM, whatever `android:process` they declare, as the
   * CLI's `--one-process`. By default each other process an app declares (`:remote`) is a JVM of
   * its own, started when something calls into one of its components, sharing the app's data
   * directory: each has its own `Application.onCreate()`, statics, pid and process name, and calls
   * into it are marshalled as the binder marshals them.
   */
  public val oneProcess: Boolean = false,
  /**
   * `--webview`: `chromium` (null, the default) draws the app's WebView with a host Chromium where
   * one is installed; `none` keeps Robolectric's, which loads nothing and starts no Chromium. Last,
   * so the constructor's earlier parameters keep their positions.
   */
  public val webview: String? = null,
  /**
   * The most JVMs one app may run, its default process included: each other `android:process` it
   * declares is a JVM of up to [maxHeap], and the APK, not the host, decides how many it declares.
   * An app declaring more is refused, unless [oneProcess] runs them all in one. Each of an app's
   * processes is also started at most [MAX_STARTS] times a session.
   */
  public val maxProcesses: Int = DEFAULT_MAX_PROCESSES,
  /**
   * Additional `SimulatorPlugin` jars (or directories of jars) added to the simulator JVM's
   * classpath beside `lib-simulator/`, discovered via `ServiceLoader`.
   */
  public val plugins: List<File> = emptyList(),
  /**
   * Google's `DeclarativeWatchFaceRuntime.apk`, as the CLI's `--dwf-runtime`. A watch whose [apks]
   * entry is a Watch Face Format face (resource-only, see [AppSimulatorLauncher.hostApk]) runs the
   * runtime as its app, with the face installed beside it and set as the watch face, over the
   * watch's system UI. Null runs a face as it is. The runtime is proprietary: a server supplies its
   * own copy, never one an app's uploader sent.
   */
  public val dwfRuntime: File? = null,
  /** Each device's own API level and display, where it is not the launch's default. */
  public val setups: Map<AppSimulatorDevice, AppSimulatorDeviceSetup> = emptyMap(),
  /**
   * Devices of [apks] that do not start with the launch: each is converted and paired (its Data
   * Layer hub exists from the start) but runs no JVM until [AppSimulatorSession.startDevice]. At
   * least one device starts with the launch.
   */
  public val deferred: Set<AppSimulatorDevice> = emptySet(),
  /**
   * Each device's app data to start from: a directory laid out as `snapshotData` writes it (the web
   * viewer's handed-over session, [AppDataArchive] unzipped). Only the device's [apks] app restores
   * it, before its `Application` is created; the jail reads it.
   */
  public val restoreData: Map<AppSimulatorDevice, File> = emptyMap(),
  /**
   * `--state` for [AppSimulatorAglose]: control commands' arguments by command, in place before the
   * app's first screen. The simulator takes it as [SimulatorJvm.PROPERTY_STATE] in [properties].
   */
  public val state: JsonObject? = null,
) {
  init {
    require(deferred.all { it in apks }) { "deferred ${deferred - apks.keys} has no entry in apks" }
    require(apks.keys.any { it !in deferred }) { "a launch starts at least one device" }
    require(setups.keys.all { it in apks }) { "setups ${setups.keys - apks.keys} has no apk" }
    require(apks.isNotEmpty()) { "an AppSimulatorLaunch needs an APK" }
    require(maxProcesses >= 1) { "maxProcesses is at least 1, not $maxProcesses" }
    require(webview == null || webview in WEBVIEW_MODES) {
      "webview is ${WEBVIEW_MODES.joinToString(", ")}, not $webview"
    }
    require(installs.keys.all { it in apks }) {
      "installs go beside a device's app: ${installs.keys - apks.keys} has no entry in apks"
    }
    require(restoreData.keys.all { it in apks }) {
      "restoreData ${restoreData.keys - apks.keys} has no apk"
    }
  }

  /** The launch as it was before [state]: kept for binary compatibility. */
  @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
  public constructor(
    apks: Map<AppSimulatorDevice, File>,
    network: String?,
    launcher: Boolean,
    maxHeap: String?,
    sdk: Int,
    properties: Map<String, String>,
    installs: Map<AppSimulatorDevice, List<File>>,
    lazyInstalls: Boolean,
    oneProcess: Boolean,
    webview: String?,
    maxProcesses: Int,
    plugins: List<File>,
    dwfRuntime: File?,
    setups: Map<AppSimulatorDevice, AppSimulatorDeviceSetup>,
    deferred: Set<AppSimulatorDevice>,
    restoreData: Map<AppSimulatorDevice, File>,
  ) : this(
    apks,
    network,
    launcher,
    maxHeap,
    sdk,
    properties,
    installs,
    lazyInstalls,
    oneProcess,
    webview,
    maxProcesses,
    plugins,
    dwfRuntime,
    setups,
    deferred,
    restoreData,
    null,
  )

  /** The launch as it was before [restoreData]: kept for binary compatibility. */
  @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
  public constructor(
    apks: Map<AppSimulatorDevice, File>,
    network: String?,
    launcher: Boolean,
    maxHeap: String?,
    sdk: Int,
    properties: Map<String, String>,
    installs: Map<AppSimulatorDevice, List<File>>,
    lazyInstalls: Boolean,
    oneProcess: Boolean,
    webview: String?,
    maxProcesses: Int,
    plugins: List<File>,
    dwfRuntime: File?,
    setups: Map<AppSimulatorDevice, AppSimulatorDeviceSetup>,
    deferred: Set<AppSimulatorDevice>,
  ) : this(
    apks,
    network,
    launcher,
    maxHeap,
    sdk,
    properties,
    installs,
    lazyInstalls,
    oneProcess,
    webview,
    maxProcesses,
    plugins,
    dwfRuntime,
    setups,
    deferred,
    emptyMap(),
  )

  /** The launch as it was before [setups] and [deferred]: kept for binary compatibility. */
  @Deprecated("Kept for binary compatibility", level = DeprecationLevel.HIDDEN)
  public constructor(
    apks: Map<AppSimulatorDevice, File>,
    network: String?,
    launcher: Boolean,
    maxHeap: String?,
    sdk: Int,
    properties: Map<String, String>,
    installs: Map<AppSimulatorDevice, List<File>>,
    lazyInstalls: Boolean,
    oneProcess: Boolean,
    webview: String?,
    maxProcesses: Int,
    plugins: List<File>,
    dwfRuntime: File?,
  ) : this(
    apks,
    network,
    launcher,
    maxHeap,
    sdk,
    properties,
    installs,
    lazyInstalls,
    oneProcess,
    webview,
    maxProcesses,
    plugins,
    dwfRuntime,
    emptyMap(),
    emptySet(),
    emptyMap(),
  )

  /** [device]'s API level: its own [setups] entry's, else the launch's. */
  public fun sdkOf(device: AppSimulatorDevice): Int = setups[device]?.sdk ?: sdk

  /** Every app of the launch: each device's [apks] entry, then its [installs], device by device. */
  public val bundle: List<Pair<AppSimulatorDevice, File>>
    get() =
      apks.entries
        .sortedBy { it.key.ordinal }
        .flatMap { (device, apk) ->
          listOf(device to apk) + installs[device].orEmpty().map { device to it }
        }

  public companion object {
    /** The lowest API level the simulator runs: its real draw traversals need API 33. */
    public const val MIN_SDK: Int = 33

    /** The level `android-simulator` simulates when not told otherwise. */
    public const val DEFAULT_SDK: Int = 37

    /** The highest API level the bundled Robolectric supports (Android 17, API 37). */
    public const val MAX_SDK: Int = 37

    /** The modes [webview] takes, as `--webview`. */
    public val WEBVIEW_MODES: List<String> = listOf("chromium", "none")

    /** [maxProcesses] when not told otherwise. */
    public const val DEFAULT_MAX_PROCESSES: Int = 4

    /** How many times one of an app's JVMs is started in a session: the first, and restarts. */
    public const val MAX_STARTS: Int = 5
  }
}

/**
 * Where a host's simulators come from and how their JVMs are started. The defaults are what the
 * environment says ([AppSimulatorLauncher.HOME_ENV], [AppSimulatorLauncher.JAVA_ENV], the shared
 * cache); a server that runs untrusted APKs passes [processBuilder] to give every child JVM a clean
 * environment or a working directory, and [sandbox] to run each in a jail.
 */
public class AppSimulatorHost(
  /**
   * The `android-simulator` distribution; null is [AppSimulatorLauncher.HOME_ENV] or the binary's.
   */
  public val home: File? = null,
  /** A Java 21+ home or `java` binary; null is [AppSimulatorLauncher.JAVA_ENV], else this JVM. */
  public val java: File? = null,
  /** The converted-APK cache; null is the one the CLI shares, `<cache>/composeai/simulator`. */
  public val cacheDir: File? = null,
  /**
   * Robolectric's provisioned `android-all` directory; null is `-Drobolectric.dependency.dir`,
   * `COMPOSE_PREVIEW_ROBOLECTRIC_DEPS_DIR`, else `<cache>/composeai/robolectric-deps`.
   */
  public val robolectricDepsDir: File? = null,
  /**
   * Builds the process for each child JVM's command line: the APK converter's and every
   * simulator's. The launcher redirects only stderr on what it returns, so the builder's
   * environment, directory and any prefix to the command are the host's to set.
   */
  public val processBuilder: (List<String>) -> ProcessBuilder = { ProcessBuilder(it) },
) {
  /**
   * The jail every child JVM runs in, the converter's and each simulator's; null runs them as they
   * are. [processBuilder] is given the sandboxed command line.
   */
  public var sandbox: AppSimulatorSandbox? = null
    private set

  /**
   * A host whose child JVMs run in [sandbox]. A constructor of its own, not a parameter of the
   * primary one, so that one's signatures (default arguments included) stay as compiled callers
   * know them.
   */
  public constructor(
    home: File? = null,
    java: File? = null,
    cacheDir: File? = null,
    robolectricDepsDir: File? = null,
    processBuilder: (List<String>) -> ProcessBuilder = { ProcessBuilder(it) },
    sandbox: AppSimulatorSandbox?,
  ) : this(home, java, cacheDir, robolectricDepsDir, processBuilder) {
    this.sandbox = sandbox
  }

  /**
   * How many APKs the converted-APK cache keeps before pruning the least recently used. A server
   * that converts its apps ahead of time sets this to cover all of them, so they never evict one
   * another and a launch never converts again.
   */
  public var cacheKeepApks: Int = ApkConversionCache.DEFAULT_KEEP_APKS

  /** The converted-APK cache's size cap, in bytes; see [cacheKeepApks]. */
  public var cacheMaxBytes: Long = ApkConversionCache.DEFAULT_MAX_BYTES

  /**
   * A directory of host builds of native libraries, filled ahead of time by `android-simulator
   * host-natives --dir` ([HostNatives.fromDirectory]): each simulator's APK gets the builds of the
   * libraries it carries on its `java.library.path`, with their system properties, and a jail reads
   * them in place. Nothing is fetched. Null: an app's native code does not load, unless
   * [AppSimulatorLaunch.properties] names a `java.library.path`.
   */
  public var hostNativesDir: File? = null

  /**
   * Google Fonts for its simulators ([GoogleFonts]): each reads the cache, read-only, and this
   * launcher fills it on demand, outside the jail. Null: Play services' fonts provider has no
   * fonts, and a Flutter app's `google_fonts` falls back, as offline.
   */
  public var fonts: GoogleFonts? = null

  /**
   * An Android CLI installed for [AppSimulatorApksim], as its own `$HOME`: `bin/android`, and what
   * that downloaded under `.android`. Null: no session runs on apksim.
   */
  public var apksimHome: File? = null

  /**
   * An installed build of aglose's apksim for [AppSimulatorAglose]: the folder with its `apksim`
   * launcher, which is only read. Null: no session runs on it.
   */
  public var agloseApksim: File? = null
}

/**
 * One app of an [AppSimulatorSession]: its device and its package, and, for one of the app's
 * processes other than its default one ([AppSimulatorLaunch.oneProcess]), that [process]'s name
 * (`<package>:remote`).
 */
public data class AppSimulatorApp(
  public val device: AppSimulatorDevice,
  public val packageName: String,
  public val process: String? = null,
) {
  /** Where the device's bus reaches it: its [process], or its package. */
  internal val address: String
    get() = process ?: packageName
}

/**
 * Running simulators, one JVM per app, each a JSON-lines control channel (the commands are
 * `compose-preview android-simulator --control stdio`'s, `docs/SIMULATOR.md`). Thread-safe:
 * commands from several threads are answered by id.
 */
public interface AppSimulatorSession : AutoCloseable {
  public val devices: List<AppSimulatorDevice>

  /** Every app, each in a JVM of its own when running: one per device, or a device's bundle. */
  public val apps: List<AppSimulatorApp>

  /**
   * Whether [app]'s JVM runs: always for each device's launch app, and for an install unless
   * [AppSimulatorLaunch.lazyInstalls] left it waiting to be needed.
   */
  public fun isRunning(app: AppSimulatorApp): Boolean

  /**
   * The app [device] shows: its launch app, until another is started
   * ([AppSimulatorLaunch.installs]).
   */
  public fun onScreen(device: AppSimulatorDevice): AppSimulatorApp

  /** True while every started device's JVM runs. */
  public val alive: Boolean

  /**
   * Whether [device] has started: always, unless the launch deferred it
   * ([AppSimulatorLaunch.deferred]) and [startDevice] has not been called for it yet.
   */
  public fun isStarted(device: AppSimulatorDevice): Boolean = device in devices

  /**
   * Start a device the launch deferred ([AppSimulatorLaunch.deferred]): its apps' JVMs, which join
   * the launch's Data Layer, so it pairs with the devices already running. Returns once its JVMs
   * run; its `ready` event follows. Does nothing for a device already started. [setup], when given,
   * replaces the launch's [AppSimulatorLaunch.setups] entry for it.
   *
   * @throws IllegalArgumentException when [device] is not one of the launch's.
   */
  public fun startDevice(device: AppSimulatorDevice, setup: AppSimulatorDeviceSetup? = null) {
    require(device in devices) { "this session runs ${devices.map { it.id }}, not ${device.id}" }
  }

  /**
   * Wait until every device has reported `ready` (its app's first activity is up).
   *
   * @return false when [timeoutMillis] passed or a JVM exited first.
   */
  public fun awaitReady(timeoutMillis: Long): Boolean

  /**
   * Send [command] (`{"cmd":…, …}`) to the app on [device]'s screen ([onScreen]) and wait for its
   * answer: a touch, a key or a screenshot goes where the user sees it.
   *
   * @return the response's `result`, or null when it carries none.
   * @throws IllegalStateException on `ok: false` (with the simulator's `error`), a timeout, or the
   *   JVM having exited.
   */
  public fun command(
    device: AppSimulatorDevice,
    command: JsonObject,
    timeoutMillis: Long = 30_000,
  ): JsonElement?

  /**
   * Send [command] to [app], on screen or not, and wait for its answer; an app not running is
   * started first ([AppSimulatorLaunch.lazyInstalls]).
   *
   * @throws IllegalArgumentException when [app] is not one of [apps].
   */
  public fun command(
    app: AppSimulatorApp,
    command: JsonObject,
    timeoutMillis: Long = 30_000,
  ): JsonElement?

  /** The OS process ids of every app's JVM, for measuring the session. */
  public fun pids(): List<Long>

  /** The OS process ids of [app]'s JVM, for measuring what each app of a bundle costs. */
  public fun pids(app: AppSimulatorApp): List<Long>

  /**
   * Freeze every JVM (`SIGSTOP`): no CPU while nobody uses it, memory kept. [resume] undoes it.
   * Never call while a [command] is waiting: its answer cannot arrive until resumed.
   */
  public fun pause()

  public fun resume()

  /** The last lines the JVM of [device]'s app on screen wrote to stderr, for diagnosing it. */
  public fun stderrTail(device: AppSimulatorDevice): List<String>

  /** The last lines [app]'s JVM wrote to stderr. */
  public fun stderrTail(app: AppSimulatorApp): List<String>

  /**
   * Why the first of the session's JVMs to end did ([ProcessDeath]): a signal, the system's
   * out-of-memory killer, or an exit status. Null while every JVM runs.
   */
  public fun death(): ProcessDeath? = null
}

/**
 * Launches the Robolectric simulator on registered APKs in this process's own children — a phone, a
 * watch, or both paired — for a host that drives it (`simulator-service`'s sessions) rather than
 * going through the `android-simulator` binary. One simulator JVM per device and no launcher JVM:
 * the CLI's own costs about 85 MB a session.
 *
 * What it shares with the CLI: the converted-APK cache (`<cache>/composeai/simulator/`, keyed by
 * APK content and converter, so a conversion either makes serves the other), the converter's
 * invocation, the simulator JVM's command line, and the Data Layer hub that pairs two.
 *
 * It runs from an `android-simulator` distribution ([HOME_ENV], else the install [BINARY_ENV]
 * names), reading its `lib-simulator/`, `lib-dex2jar/` and Robolectric (`lib-robolectric/`, else
 * `lib-daemon-android/`); `-Dcomposeai.cli.lib<Name>Dir` overrides any one of them, as for the CLI.
 * `android.jar` comes from `ANDROID_HOME` / `ANDROID_SDK_ROOT`.
 *
 * Host builds of an app's native libraries come only from a provisioned directory
 * ([AppSimulatorHost.hostNativesDir]); the CLI's download of them is not carried over, nor live
 * reload, the virtual adb device or scenario runs.
 */
public object AppSimulatorLauncher {
  /** `COMPOSE_PREVIEW_SIMULATOR_JAVA`: a Java 21+ home or `java` binary for the simulator JVMs. */
  public const val JAVA_ENV: String = "COMPOSE_PREVIEW_SIMULATOR_JAVA"

  public const val MIN_JAVA: Int = 21

  /** `ANDROID_SIMULATOR_HOME`: an `android-simulator` distribution (the directory over `bin/`). */
  public const val HOME_ENV: String = "ANDROID_SIMULATOR_HOME"

  /**
   * `COMPOSE_PREVIEW_SIMULATOR`: the `android-simulator` binary `compose-preview` execs; its
   * distribution is the directory over its `bin/`.
   */
  public const val BINARY_ENV: String = "COMPOSE_PREVIEW_SIMULATOR"

  private const val ROBOLECTRIC_DEPS_DIR_ENV = "COMPOSE_PREVIEW_ROBOLECTRIC_DEPS_DIR"

  private val JSON = Json { ignoreUnknownKeys = true }
  internal const val STDERR_LINES = 60
  /** `:simulator-host`'s `AppFiles.RESTORE_PROPERTY`: the snapshot an app's data starts from. */
  private const val RESTORE_DATA_PROPERTY = "composeai.simulator.restoreData"
  internal const val STDERR_LINE_BYTES = 2_000

  /** The longest control line: a reply carrying a screenshot as base64. */
  internal const val MAX_CONTROL_LINE_BYTES = 16 * 1024 * 1024
  private const val MAX_QUEUED_EVENTS = 1024
  private const val CLOSE_GRACE_SECONDS = 5L
  private const val EXIT_WAIT_SECONDS = 2L

  internal data class Environment(
    val java: File,
    val simulatorJars: List<File>,
    val robolectricJars: List<File>,
    val dex2jarJars: List<File>,
    val androidJar: File,
  )

  /** Why a simulator cannot start on this host, or null when it can. */
  public fun unavailableReason(host: AppSimulatorHost = AppSimulatorHost()): String? =
    resolveEnvironment(host = host).second
      ?: host.sandbox?.unavailableReason()?.let { "the simulator's sandbox cannot run here: $it" }

  /**
   * The API levels a launch on [host] can run, from [AppSimulatorLaunch.MIN_SDK] to
   * [AppSimulatorLaunch.MAX_SDK]: those whose `android-all` is in the provisioned directory or, for
   * a sandboxed simulator (which cannot download one), in Robolectric's Maven repository. An
   * unsandboxed simulator resolves any level through Maven. Always the default level, which a
   * launch that names none runs.
   */
  public fun availableSdks(host: AppSimulatorHost = AppSimulatorHost()): List<Int> {
    val levels = (AppSimulatorLaunch.MIN_SDK..AppSimulatorLaunch.MAX_SDK).toList()
    val environment =
      resolveEnvironment(host = host).first ?: return listOf(AppSimulatorLaunch.DEFAULT_SDK)
    if (host.sandbox == null) return levels
    val deps =
      host.robolectricDepsDir?.absoluteFile?.takeIf(File::isDirectory) ?: robolectricDepsDir()
    val maven = robolectricMavenDir()
    return levels.filter { level ->
      level == AppSimulatorLaunch.DEFAULT_SDK ||
        RobolectricAndroidAll.fileName(environment.robolectricJars, level)?.let { name ->
          (deps != null && File(deps, name).isFile) ||
            (maven != null && maven.walkTopDown().maxDepth(4).any { it.name == name })
        } == true
    }
  }

  internal fun resolveEnvironment(
    env: (String) -> String? = System::getenv,
    property: (String) -> String? = System::getProperty,
    host: AppSimulatorHost = AppSimulatorHost(),
  ): Pair<Environment?, String?> {
    val java =
      javaBinary(host.java, env)
        ?: return null to
          "the simulator needs Java $MIN_JAVA+ (set \$$JAVA_ENV to a JDK $MIN_JAVA home, or run on one)"
    val home = host.home ?: distribution(env)
    val simulatorJars = sidecarJars(home, "lib-simulator", property)
    if (simulatorJars.none { it.name.startsWith(SimulatorJvm.HOST_JAR_PREFIX) }) {
      return null to "the simulator needs `lib-simulator/` (${searched(home, "lib-simulator")})"
    }
    val robolectricJars =
      sidecarJars(home, "lib-robolectric", property).ifEmpty {
        sidecarJars(home, "lib-daemon-android", property)
      }
    if (robolectricJars.isEmpty()) {
      return null to
        "the simulator needs Robolectric: `lib-robolectric/` or `lib-daemon-android/` " +
          "(${searched(home, "lib-robolectric")})"
    }
    val dex2jarJars = sidecarJars(home, "lib-dex2jar", property)
    if (dex2jarJars.isEmpty()) {
      return null to
        "the simulator needs `lib-dex2jar/` to convert APKs (${searched(home, "lib-dex2jar")})"
    }
    val androidJar =
      androidJar(env)
        ?: return null to
          "the simulator needs an Android SDK platform's android.jar (set ANDROID_HOME or ANDROID_SDK_ROOT)"
    // Absolute, as every path a child JVM is given must be: a host's processBuilder may start it in
    // another directory.
    return Environment(
      java.absoluteFile,
      simulatorJars.map { it.absoluteFile },
      robolectricJars.map { it.absoluteFile },
      dex2jarJars.map { it.absoluteFile },
      androidJar.absoluteFile,
    ) to null
  }

  /** The `android-simulator` distribution: [HOME_ENV], else the one over [BINARY_ENV]'s `bin/`. */
  internal fun distribution(env: (String) -> String? = System::getenv): File? {
    env(HOME_ENV)
      ?.takeIf { it.isNotBlank() }
      ?.let {
        return File(it)
      }
    val binary = env(BINARY_ENV)?.takeIf { it.isNotBlank() }?.let(::File) ?: return null
    return binary.absoluteFile.parentFile?.parentFile
  }

  /** `-Dcomposeai.cli.lib<Name>Dir` for a sidecar: the CLI's override, honoured here too. */
  internal fun sidecarProperty(name: String): String =
    "composeai.cli." +
      name
        .split('-')
        .mapIndexed { i, part -> if (i == 0) part else part.replaceFirstChar(Char::uppercase) }
        .joinToString("") +
      "Dir"

  /** The jars of sidecar [name]: its property's directory if set, else [home]'s. */
  internal fun sidecarJars(
    home: File?,
    name: String,
    property: (String) -> String? = System::getProperty,
  ): List<File> {
    val dir =
      property(sidecarProperty(name))?.takeIf { it.isNotBlank() }?.let(::File)
        ?: home?.let { File(it, name) }
        ?: return emptyList()
    return dir
      .listFiles { f -> f.isFile && f.name.endsWith(".jar") }
      ?.sortedBy { it.name }
      .orEmpty()
  }

  private fun searched(home: File?, name: String): String =
    listOfNotNull(
        "-D${sidecarProperty(name)}",
        home?.let { File(it, name).path } ?: "\$$HOME_ENV or \$$BINARY_ENV unset",
      )
      .joinToString(", ", prefix = "looked in ")

  /** The highest `platforms/android-N/android.jar` under `ANDROID_HOME` / `ANDROID_SDK_ROOT`. */
  internal fun androidJar(env: (String) -> String? = System::getenv): File? {
    val root =
      listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")
        .firstNotNullOfOrNull { env(it)?.takeIf(String::isNotBlank) }
        ?.let(::File) ?: return null
    return File(root, "platforms")
      .listFiles { f -> f.isDirectory && f.name.startsWith("android-") }
      .orEmpty()
      .mapNotNull { platform ->
        val jar = File(platform, "android.jar").takeIf(File::isFile) ?: return@mapNotNull null
        val level =
          Regex("""android-(\d+)(?:\.(\d+))?""").matchEntire(platform.name)?.let {
            it.groupValues[1].toInt() * 1_000 + (it.groupValues[2].toIntOrNull() ?: 0)
          } ?: return@mapNotNull null
        level to jar
      }
      .maxByOrNull { it.first }
      ?.second
  }

  /**
   * Robolectric's provisioned `android-all` directory: `-Drobolectric.dependency.dir`, else
   * `COMPOSE_PREVIEW_ROBOLECTRIC_DEPS_DIR`, else the shared `<cache>/composeai/robolectric-deps`.
   */
  private fun robolectricDepsDir(): File? {
    val explicit =
      System.getProperty("robolectric.dependency.dir")?.takeIf { it.isNotBlank() }
        ?: System.getenv(ROBOLECTRIC_DEPS_DIR_ENV)?.takeIf { it.isNotBlank() }
    if (explicit != null) return File(explicit).absoluteFile.takeIf(File::isDirectory)
    return composeAiCacheDir("robolectric-deps").takeIf(File::isDirectory)
  }

  /**
   * [explicit], else `$JAVA_ENV` (a home or a binary), else this JVM's own: the first that is Java
   * [MIN_JAVA]+.
   */
  internal fun javaBinary(
    explicit: File? = null,
    env: (String) -> String? = System::getenv,
  ): File? {
    val candidates =
      listOfNotNull(
        explicit,
        env(JAVA_ENV)?.takeIf { it.isNotBlank() }?.let(::File),
        File(System.getProperty("java.home")),
      )
    for (given in candidates) {
      // A binary through a symlink (`/usr/bin/java`) has its JDK where the link points, not
      // beside the link.
      val candidate =
        if (given.isFile) runCatching { given.canonicalFile }.getOrDefault(given) else given
      val home = if (candidate.isFile) candidate.parentFile?.parentFile else candidate
      val binary = if (candidate.isFile) candidate else File(candidate, "bin/java")
      if (!binary.canExecute() || home == null) continue
      val feature = featureVersion(home) ?: continue
      if (feature >= MIN_JAVA) return binary
    }
    return null
  }

  /** The feature version a JDK's `release` file names (`JAVA_VERSION="21.0.2"`), or null. */
  internal fun featureVersion(javaHome: File): Int? = runCatching {
    File(javaHome, "release")
      .readLines()
      .first { it.startsWith("JAVA_VERSION=") }
      .substringAfter('=')
      .trim('"')
      .split('.', '-', '+')
      .first()
      .toInt()
  }
    .getOrNull()

  /**
   * [apk]'s converted classes, converting it now if no entry for it exists. Start-up does this
   * itself; calling it ahead (when an APK is registered) moves a first conversion, which can take a
   * minute, off the first session's path.
   *
   * @throws IllegalStateException when the simulator is unavailable or the conversion fails.
   */
  public fun prepare(apk: File, host: AppSimulatorHost = AppSimulatorHost()): File {
    val (environment, reason) = resolveEnvironment(host = host)
    checkNotNull(environment) { reason ?: "the simulator is unavailable" }
    return convert(environment, host, cache(host), apk.absoluteFile).classesJar
  }

  /**
   * Whether [prepare] (and so a start) would find [apk] already converted by this simulator's
   * converter: true means no conversion runs. False when the simulator is unavailable.
   */
  public fun isPrepared(apk: File, host: AppSimulatorHost = AppSimulatorHost()): Boolean {
    val environment = resolveEnvironment(host = host).first ?: return false
    if (useLazyApksimDex(AppSimulatorLaunch.DEFAULT_SDK)) {
      if (host.sandbox == null) return true
      return isApksimPackReady(apksimPackDir(host, environment, apk.absoluteFile))
    }
    return cache(host).has(apk.absoluteFile, converterStamp(environment))
  }

  /**
   * The APK whose code runs for [apk] on a watch: [dwfRuntime] when [apk] is a Watch Face Format
   * face and there is a runtime, else [apk] itself. A host converts this one ahead ([prepare]), not
   * the face, which has no code of its own.
   */
  /**
   * Whether [apk] has complication data sources or Wear Widgets: run on a watch, it gets the
   * watch's system UI, which puts them on its face and in its carousel (unless the launch sets
   * `composeai.simulator.autoSurfaces` to `false`).
   */
  public fun hasWearSurfaces(apk: File): Boolean = ApkPackage.hasWearSurfaces(apk)

  public fun hostApk(apk: File, dwfRuntime: File?): File =
    if (dwfRuntime != null && ApkPackage.isWatchFaceFormat(apk)) dwfRuntime else apk

  /**
   * What runs a Watch Face Format [face] on the DWF runtime, as the CLI's `--dwf-runtime`: the face
   * installed beside the runtime and set as the watch face ([pkg], its package), the watch's system
   * UI shown, and no activity of the runtime's launched. Pure, for tests.
   */
  internal fun watchFaceProperties(face: File, pkg: String): Map<String, String> =
    mapOf(
      SimulatorJvm.PROPERTY_WFF_APKS to face.path,
      SimulatorJvm.PROPERTY_WATCHFACE to pkg,
      SimulatorJvm.PROPERTY_LAUNCHER to "true",
      SimulatorJvm.PROPERTY_NO_LAUNCH to "true",
    )

  internal fun cacheRoot(host: AppSimulatorHost): File =
    host.cacheDir?.absoluteFile ?: composeAiCacheDir("simulator").absoluteFile

  private fun cache(host: AppSimulatorHost): ApkConversionCache =
    ApkConversionCache(
      cacheRoot(host),
      keepApks = host.cacheKeepApks,
      maxBytes = host.cacheMaxBytes,
    )

  /** The CLI's stamp exactly, so an APK either converts serves the other. */
  private fun converterStamp(environment: Environment): String {
    val converterJars =
      ApkConverter.converterJars(environment.simulatorJars, environment.dex2jarJars)
    val provided = ApkConverter.providedJars(environment.robolectricJars)
    return ApkConversionCache.converterStamp(converterJars + provided, environment.androidJar)
  }

  internal fun useLazyApksimDex(
    sdk: Int,
    launchProperties: Map<String, String> = emptyMap(),
  ): Boolean {
    val configured =
      launchProperties["composeai.simulator.dexTranslator"]
        ?: System.getProperty("composeai.simulator.dexTranslator")
        ?: System.getenv("ANDROID_SIMULATOR_DEX_TRANSLATOR")
    return when {
      configured.equals("apksim", ignoreCase = true) -> true
      configured.equals("dex2jar", ignoreCase = true) -> false
      else -> sdk == 37
    }
  }

  internal fun computeFramesEnabled(launchProperties: Map<String, String> = emptyMap()): Boolean {
    val configured =
      launchProperties["composeai.simulator.dexTranslator.computeFrames"]
        ?: System.getProperty("composeai.simulator.dexTranslator.computeFrames")
        ?: System.getenv("ANDROID_SIMULATOR_DEX_COMPUTE_FRAMES")
    return configured.equals("true", ignoreCase = true)
  }

  internal fun apksimPackDir(
    host: AppSimulatorHost,
    environment: Environment,
    apk: File,
    launchProperties: Map<String, String> = emptyMap(),
  ): File {
    val computeFrames = computeFramesEnabled(launchProperties)
    val apkSha = ApkConversionCache.rememberedSha256(apk)
    val apksimJar =
      environment.simulatorJars.firstOrNull { it.name.startsWith("simulator-aglose-apksim") }
    val stampInput =
      "${apksimJar?.name.orEmpty()}:${apksimJar?.length() ?: 0}:${apksimJar?.lastModified() ?: 0}:${if (computeFrames) "f" else "nf"}"
    val stamp =
      java.security.MessageDigest.getInstance("SHA-256")
        .digest(stampInput.toByteArray())
        .take(8)
        .joinToString("") { "%02x".format(it) }
    return File(cacheRoot(host), "apksim-packs/$apkSha/$stamp")
  }

  internal fun isApksimPackReady(packDir: File): Boolean = File(packDir, ".ready").isFile

  private fun prebuildApksimPack(
    environment: Environment,
    host: AppSimulatorHost,
    apk: File,
    packDir: File,
    computeFrames: Boolean,
  ): Boolean {
    if (isApksimPackReady(packDir)) return true
    val sandbox = host.sandbox
    val readyFile = File(packDir, ".ready")
    packDir.mkdirs()
    val prebuildCp = environment.simulatorJars + environment.robolectricJars
    val cmd =
      listOf(
        environment.java.path,
        "-Xmx1g",
        "-XX:TieredStopAtLevel=1",
        "-Dcomposeai.simulator.dexTranslator.computeFrames=$computeFrames",
        "-cp",
        prebuildCp.joinToString(File.pathSeparator) { it.path },
        "ee.schimke.composeai.simulator.aglose.DexPackPrebuilder",
        apk.path,
        packDir.path,
        environment.androidJar.path,
      )
    val wrapped =
      if (sandbox == null) cmd
      else {
        val reads =
          setOfNotNull(SandboxPolicy.jdkOf(environment.java), apk, environment.androidJar) +
            prebuildCp
        sandbox.converter(cmd, readyFile, reads)
      }
    return runCatching {
        val proc = host.processBuilder(wrapped).redirectErrorStream(true).start()
        val output = proc.inputStream.bufferedReader().readText()
        val exit = proc.waitFor()
        if (exit != 0) {
          System.err.println(
            "android-simulator: .pack prebuild skipped (exit $exit): " +
              output.lines().takeLast(5).joinToString(" | "),
          )
        }
        val ok = exit == 0 && isApksimPackReady(packDir)
        if (ok) {
          val apkDir = packDir.parentFile
          apkDir?.setLastModified(System.currentTimeMillis())
          apkDir?.parentFile?.let { packsRoot ->
            pruneApksimPacks(packsRoot, host.cacheKeepApks, host.cacheMaxBytes, apkDir, packDir)
          }
        }
        ok
      }
      .onFailure { System.err.println("android-simulator: .pack prebuild skipped: ${it.message}") }
      .getOrDefault(false)
  }

  /**
   * Bounds `<cacheRoot>/apksim-packs/` by [keepApks] and [maxBytes] (LRU by mtime), while keeping
   * [keepApkDir] and its active [keepStampDir].
   */
  internal fun pruneApksimPacks(
    packsRoot: File,
    keepApks: Int,
    maxBytes: Long,
    keepApkDir: File? = null,
    keepStampDir: File? = null,
  ) {
    if (!packsRoot.isDirectory) return
    val keepApkCanon = keepApkDir?.absoluteFile
    val keepStampCanon = keepStampDir?.absoluteFile
    if (keepApkCanon != null && keepStampCanon != null) {
      keepApkCanon
        .listFiles { f -> f.isDirectory && f.absoluteFile != keepStampCanon }
        ?.forEach { runCatching { it.deleteRecursively() } }
    }
    val apkDirs =
      packsRoot.listFiles { f -> f.isDirectory }.orEmpty().sortedByDescending { it.lastModified() }
    var keptCount = 0
    var keptBytes = 0L
    for (dir in apkDirs) {
      val size = runCatching {
        dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
      }
        .getOrDefault(0L)
      val isCurrent = keepApkCanon != null && dir.absoluteFile == keepApkCanon
      if (isCurrent || (keptCount < keepApks && (keptBytes + size <= maxBytes || keptCount == 0))) {
        keptCount++
        keptBytes += size
      } else {
        runCatching { dir.deleteRecursively() }
      }
    }
  }

  private fun convert(
    environment: Environment,
    host: AppSimulatorHost,
    cache: ApkConversionCache,
    apk: File,
    sdk: Int = AppSimulatorLaunch.DEFAULT_SDK,
    launchProperties: Map<String, String> = emptyMap(),
  ): ApkConversionCache.Entry {
    if (useLazyApksimDex(sdk, launchProperties)) {
      val cached =
        if (host.sandbox != null) {
          val packDir = apksimPackDir(host, environment, apk, launchProperties)
          val already = isApksimPackReady(packDir)
          if (already) {
            packDir.parentFile?.setLastModified(System.currentTimeMillis())
          } else {
            prebuildApksimPack(
              environment,
              host,
              apk,
              packDir,
              computeFramesEnabled(launchProperties),
            )
          }
          already
        } else {
          false
        }
      return ApkConversionCache.Entry(
        apk,
        "{\"translator\":\"apksim\",\"lazy\":true}",
        cached = cached,
      )
    }
    val converterJars =
      ApkConverter.converterJars(environment.simulatorJars, environment.dex2jarJars)
    val provided = ApkConverter.providedJars(environment.robolectricJars)
    val stamp = converterStamp(environment)
    val sandbox = host.sandbox
    return cache.ensure(apk, stamp) { out, previous ->
      ApkConverter.convert(
        environment.java,
        converterJars,
        apk,
        out,
        environment.androidJar,
        previous,
        provided = provided,
        // dex2jar parses the APK, which may be hostile: in the sandbox, with no network, writing
        // only its cache entry.
        processBuilder =
          if (sandbox == null) host.processBuilder
          else
            { command ->
              val reads =
                setOfNotNull(
                  SandboxPolicy.jdkOf(environment.java),
                  apk,
                  environment.androidJar,
                  previous,
                ) + converterJars + provided
              host.processBuilder(sandbox.converter(command, out, reads))
            },
      )
    }
  }

  /**
   * Start [launch]'s simulators and return once every JVM runs (not once its app is up: see
   * [AppSimulatorSession.awaitReady]). [onEvent] receives each line a simulator prints unasked —
   * `ready`, `activity`, `notification`, … — with the device it came from, on a reader thread.
   *
   * @throws IllegalStateException when the simulator is unavailable or an APK cannot be converted.
   */
  public fun start(
    launch: AppSimulatorLaunch,
    host: AppSimulatorHost = AppSimulatorHost(),
    /** Pooled JVMs ([AppSimulatorPool]) a launch of one app may start on, instead of a new one. */
    pool: AppSimulatorPool? = null,
    onEvent: (AppSimulatorDevice, JsonObject) -> Unit = { _, _ -> },
  ): AppSimulatorSession {
    val (environment, reason) = resolveEnvironment(host = host)
    checkNotNull(environment) { reason ?: "the simulator is unavailable" }
    host.sandbox?.unavailableReason()?.let {
      throw IllegalStateException("the simulator's sandbox cannot run here: $it")
    }
    val cache = cache(host)
    val held = java.util.concurrent.CopyOnWriteArrayList<Closeable>()
    val hubs = mutableListOf<DataLayerHub>()
    val sdcards = mutableListOf<File>()
    try {
      // Absolute: a host's processBuilder may start each JVM in a directory of its own.
      // A watch's Watch Face Format face runs on the DWF runtime: the runtime is the app, and the
      // face, keyed by the runtime's entry, is installed beside it.
      val faces = mutableMapOf<Pair<AppSimulatorDevice, File>, File>()
      val apps0 =
        launch.bundle.map { (device, given) ->
          val apk = given.absoluteFile
          val runs =
            if (device == AppSimulatorDevice.WATCH && given == launch.apks[device]) {
              hostApk(apk, launch.dwfRuntime?.absoluteFile)
            } else apk
          (device to runs).also { if (runs != apk) faces[it] = apk }
        }
      // Names the APK chose, refused unless Android's own: they reach each JVM's command line.
      for ((_, apk) in apps0.distinct() + faces.values.map { AppSimulatorDevice.WATCH to it }) {
        AndroidNames.requireValid(apk, ApkPackage.name(apk), ApkPackage.processes(apk))
      }
      // Each app's other processes (android:process): the same APK, a JVM each, started when
      // something calls into them.
      val processes =
        if (launch.oneProcess) emptyMap()
        else apps0.associateWith { (_, apk) -> otherProcesses(apk, launch.maxProcesses) }
      val bundle = apps0 + apps0.flatMap { entry -> processes[entry].orEmpty().map { entry } }
      val apps =
        apps0.map { (device, apk) -> AppSimulatorApp(device, packageOf(apk)) } +
          apps0.flatMap { (device, apk) ->
            processes[device to apk].orEmpty().map {
              AppSimulatorApp(device, packageOf(apk), process = it)
            }
          }
      for (device in launch.apks.keys) {
        apps
          .filter { it.device == device && it.process == null }
          .groupBy { it.packageName }
          .filterValues { it.size > 1 }
          .keys
          .firstOrNull()
          ?.let {
            throw IllegalArgumentException("$it is on ${device.id} twice: one package per app")
          }
      }
      val firsts =
        bundle.indices.filter { i -> bundle.indexOfFirst { it.first == bundle[i].first } == i }
      // Each device's launch app starts now; an install too, unless it waits to be needed. An app's
      // other processes start when something calls into them.
      val startsWithDevice =
        (if (launch.lazyInstalls) firsts else bundle.indices.toList()).filter {
          apps[it].process == null
        }
      // A deferred device's apps start with the device, when it is asked for.
      val eager = startsWithDevice.filter { bundle[it].first !in launch.deferred }
      val session = java.util.concurrent.atomic.AtomicReference<Session?>()
      // Set when the session closes: a lazy start still converting then takes no hold and starts no
      // JVM, since close() has already released what the session held.
      val closed = java.util.concurrent.atomic.AtomicBoolean(false)
      // A launch of one app on one device may start its app's first process on a pooled JVM
      // ([AppSimulatorPool]); an app's other processes start as any launch's, when called. It is
      // taken now, since the session's shared files go in its jail's share.
      // A jail's JVM sees itself as pid 2, as every other jail's does: each of the session's is
      // told
      // one of its own, which its device's other apps and processes know it by.
      val jailPids = java.util.concurrent.atomic.AtomicInteger(JAIL_FIRST_PID)
      val pooledIndex: Int? = eager.firstOrNull { i ->
        val (device, _) = bundle[i]
        pool != null &&
          i in firsts &&
          launch.installs[device].isNullOrEmpty() &&
          apps.count { it.device == device && it.process == null } == 1 &&
          launch.plugins.isEmpty() &&
          launch.properties.keys.none(::fixedWhenPooled)
      }
      val pooledUsed = java.util.concurrent.ConcurrentHashMap.newKeySet<Int>()
      val pooledJvm =
        java.util.concurrent.atomic.AtomicReference(
          pooledIndex?.let { i ->
            val (device, apk) = bundle[i]
            val natives = hostNatives(host, apk, launch.sdkOf(device), launch.properties)
            if (natives.dirs.all { dir -> nativeRoots(host).any { dir.startsWith(it) } }) {
              pool!!.take(poolKey(launch, device), host.sandbox)
            } else null
          },
        )
      // Never bound (the session failed first): it ends with the session.
      held += Closeable {
        pooledJvm.getAndSet(null)?.let { jvm ->
          runCatching { jvm.process.destroyForcibly() }
          jvm.jail?.let { runCatching { it.close() } }
        }
      }
      // Sandboxed, what a session's JVMs share lives in a directory of its own under the sandbox's:
      // the hubs' Unix sockets (a jail has a loopback of its own, not this host's) and each
      // device's /sdcard. Deleted with the session, without following links an app left there.
      // On a pooled JVM, that directory is its jail's share, made writable to it before its app was
      // known.
      val shared =
        host.sandbox?.let { sandbox ->
          (pooledJvm.get()?.jail?.adoptShare()
              ?: sandbox.workDir.absoluteFile.also(File::mkdirs).let {
                java.nio.file.Files.createTempDirectory(it.toPath(), "s-").toFile()
              })
            .also { dir -> held += Closeable { SandboxFiles.deleteTree(dir) } }
        }
      fun sharedDir(name: String): File =
        if (shared == null) {
          java.nio.file.Files.createTempDirectory(name).toFile().also { sdcards += it }
        } else java.nio.file.Files.createTempDirectory(shared.toPath(), name).toFile()
      // Held for cleanup before its socket is bound: a bind that fails (a socket path over the
      // platform's limit, say) still closes the hub's loopback server with the rest.
      // Sandboxed, on its socket alone: a loopback port would be open to the rest of the host.
      fun DataLayerHub.reachable(name: String): DataLayerHub = apply {
        hubs += this
        if (shared == null) start() else startOn(File(shared, "$name.sock"))
      }
      // Devices share the Wearable Data Layer; the apps of one device share its bus and /sdcard.
      val dataLayer = if (launch.apks.size > 1) DataLayerHub().reachable("dl") else null
      val onDemand = launch.lazyInstalls || apps.any { it.process != null }
      val buses =
        (launch.installs.filterValues { it.isNotEmpty() }.keys +
            apps.filter { it.process != null }.map { it.device })
          .associateWith { device ->
            DataLayerHub(
                startOnDemand =
                  if (!onDemand) null
                  else { pkg -> session.get()?.startOnDemand(device, pkg) ?: false },
                // Each of the device's JVMs, and room for one restarting.
                maxConnections = apps.count { it.device == device } * 2 + 2,
              )
              .reachable("bus-${device.id}")
          }
      val sdcardOf = buses.keys.associateWith { sharedDir("app-simulator-${it.id}-sdcard") }
      // An app of several processes keeps one data directory, which each of its processes opens.
      val processData =
        apps0
          .filter { processes[it].orEmpty().isNotEmpty() }
          .associateWith { sharedDir("app-simulator-process-data") }
      // Robolectric's offline directory is checked per API level: each device may run its own.
      val robolectricBySdk = ConcurrentHashMap<Int, Map<String, String>>()
      fun robolectricFor(sdk: Int) =
        robolectricBySdk.getOrPut(sdk) { robolectricProperties(environment, host, sdk) }
      // A deferred device's setup may be given when it starts ([AppSimulatorSession.startDevice]).
      val setups = ConcurrentHashMap(launch.setups)
      // Each conversion is held as soon as it is made, and for the session's life: converting the
      // next APK can take a minute, and an entry left unheld meanwhile can be pruned by another
      // conversion sharing the cache, leaving the simulator a deleted classes jar.
      val conversions = arrayOfNulls<ApkConversionCache.Entry>(bundle.size)
      fun conversion(i: Int): ApkConversionCache.Entry =
        synchronized(conversions) {
          conversions[i]
            ?: convert(
                environment,
                host,
                cache,
                bundle[i].second,
                launch.sdkOf(bundle[i].first),
                launch.properties,
              )
              .also {
                val hold = cache.use(it)
                if (closed.get()) {
                  hold.close()
                  throw IllegalStateException("the session closed")
                }
                held += hold
                conversions[i] = it
              }
        }
      // Only a device's own app restores the data handed over, never an install beside it.
      fun restoreOf(device: AppSimulatorDevice, apk: File): File? =
        launch.restoreData[device]?.takeIf { launch.apks[device] == apk }
      fun launchApp(i: Int): DeviceProcess {
        val (device, apk) = bundle[i]
        val launchNow = launch.copy(setups = setups.toMap())
        val robolectric = robolectricFor(launchNow.sdkOf(device))
        val deviceProperties =
          (buses[device]?.let { bus ->
            deviceBusProperties(
              busAddress = bus.address,
              // The device's other apps: neither this one nor its own processes, and each once,
              // though an app of several processes has an entry per process.
              peers =
                bundle
                  .filter { other -> other.first == device && other.second != apk }
                  .map { it.second }
                  .distinct(),
              sdcard = sdcardOf.getValue(device),
              background = i !in firsts,
              oneProcess = launch.oneProcess,
            )
          } ?: emptyMap()) +
            (processData[device to apk]?.let { data ->
              processProperties(
                processes = ApkPackage.processes(apk),
                process = apps[i].process,
                data = data,
              )
            } ?: emptyMap()) +
            (faces[device to apk]?.let { face -> watchFaceProperties(face, packageOf(face)) }
              ?: emptyMap()) +
            (restoreOf(device, apk)?.let { mapOf(RESTORE_DATA_PROPERTY to it.path) }
              ?: emptyMap()) +
            (if (host.sandbox == null) emptyMap()
            else mapOf(PROPERTY_PID to "${jailPids.getAndIncrement()}"))
        val classes = conversion(i).classesJar
        val dexPackDir =
          if (
            host.sandbox != null && useLazyApksimDex(launchNow.sdkOf(device), launchNow.properties)
          ) {
            apksimPackDir(host, environment, apk, launchNow.properties).takeIf(::isApksimPackReady)
          } else null
        val natives = hostNatives(host, apk, launchNow.sdkOf(device), launchNow.properties)
        // Only the first start of each eligible primary app: a restart is a JVM of its own.
        val takePooled =
          if (i == pooledIndex) {
            pooledJvm.getAndSet(null)
          } else if (
            pool != null &&
              i in firsts &&
              pooledUsed.add(i) &&
              launch.installs[device].isNullOrEmpty() &&
              (host.sandbox == null || device !in buses) &&
              apps.count { it.device == device && it.process == null } == 1 &&
              launch.plugins.isEmpty() &&
              launchNow.properties.keys.none(::fixedWhenPooled) &&
              natives.dirs.all { dir -> nativeRoots(host).any { dir.startsWith(it) } }
          ) {
            pool.take(poolKey(launchNow, device), host.sandbox)
          } else {
            null
          }
        if (takePooled != null) {
          val hubAddr =
            try {
              if (dataLayer == null) null
              else if (i == pooledIndex || takePooled.jail == null) dataLayer.address
              else {
                val share =
                  checkNotNull(takePooled.jail.shareDir) { "pooled jail has no share directory" }
                dataLayer.addListener(File(share, "dl.sock")).path
              }
            } catch (e: Throwable) {
              runCatching { takePooled.process.destroyForcibly() }
              takePooled.jail?.let { runCatching { it.close() } }
              throw e
            }
          return bindPooled(
            takePooled,
            app = apps[i],
            environment = environment,
            launch = launchNow,
            device = device,
            apk = apk,
            classes = classes,
            robolectricProperties = robolectric,
            deviceProperties = natives.properties + deviceProperties,
            restore = restoreOf(device, apk),
            face = faces[device to apk],
            libraryPath = libraryPath(natives),
            network = host.sandbox?.network,
            dexPackDir = dexPackDir,
            hubAddress = hubAddr,
          )
        }
        // The jail is the JVM's own, closed with it: a restart gets a new one, and the old one
        // goes.
        val jail = host.sandbox?.simulator()
        // The jail is closed here until a DeviceProcess owns it: a session that closed meanwhile,
        // or a command that could not be built, leaves no jail directory or proxy behind.
        try {
          // With no provisioned directory, Robolectric resolves android-all from the host's Maven
          // repository, bound in read-only; named, since the jail's user.home has none.
          val mavenDir = if (jail != null && robolectric.isEmpty()) robolectricMavenDir() else null
          val jailProperties =
            jail?.properties.orEmpty() +
              (mavenDir?.let { mapOf(MAVEN_REPO_PROPERTY to mavenRepository(it).path) }
                ?: emptyMap()) +
              (dexPackDir?.let { mapOf("composeai.simulator.dexTranslator.cacheDir" to it.path) }
                ?: emptyMap())
          val pluginJars = SimulatorJvm.resolvePluginJars(launch.plugins)
          val command =
            command(
              environment = environment,
              launch = launchNow,
              device = device,
              apk = apk,
              classes = classes,
              hubAddress = dataLayer?.address,
              robolectricProperties = robolectric,
              deviceProperties = natives.properties + deviceProperties + jailProperties,
              pluginJars = pluginJars,
              libraryPath = libraryPath(natives),
            )
          check(!closed.get()) { "the session closed" }
          // A jail reaches its hubs by their sockets, bound in, and writes the /sdcard and data
          // directory it shares with its device's other apps.
          val jailed =
            jail?.wrap(
              command,
              // Exactly what this launcher put on the command line, never found in it.
              reads =
                setOfNotNull(
                  SandboxPolicy.jdkOf(environment.java),
                  apk,
                  classes,
                  dexPackDir,
                  environment.androidJar,
                  mavenDir,
                  robolectric["robolectric.dependency.dir"]?.let(::File),
                ) +
                  environment.simulatorJars +
                  pluginJars +
                  environment.robolectricJars +
                  // The device's other apps' APKs, whose manifests this one reads.
                  bundle.filter { it.first == device }.map { it.second } +
                  // A watch face the runtime installs and draws.
                  listOfNotNull(faces[device to apk]) +
                  // The app data it starts from.
                  listOfNotNull(restoreOf(device, apk)) +
                  // Host builds of its native libraries.
                  natives.dirs +
                  // Google Fonts, filled by this launcher.
                  fontReads(host) +
                  // Project Leyden AOT / Dynamic AppCDS archive, if active on this JVM command.
                  SimulatorJvm.archiveReadFiles(command),
              sockets = setOfNotNull(dataLayer?.socket, buses[device]?.socket),
              extraWrite = setOfNotNull(sdcardOf[device], processData[device to apk]),
            ) ?: command
          val process =
            ChildProcesses.start(
              host.processBuilder(jailed).redirectError(ProcessBuilder.Redirect.PIPE),
            )
          return DeviceProcess(apps[i], process, jail)
        } catch (e: Throwable) {
          jail?.let { runCatching { it.close() } }
          throw e
        }
      }
      // Converted before any JVM starts, so a slow conversion holds up no running simulator.
      eager.forEach(::conversion)
      // The session exists, and answers the hubs, before any JVM starts: the first can call a lazy
      // install while the next is still starting.
      val created =
        Session(
          apps = apps,
          launched = eager.map { apps[it] },
          launchApp = { app -> launchApp(apps.indexOf(app)) },
          deferred = launch.deferred,
          setSetup = { device, setup -> setups[device] = setup },
          deviceStarts =
            launch.deferred.associateWith { device ->
              startsWithDevice.filter { bundle[it].first == device }.map { apps[it] }
            },
          buses = buses,
          hubs = hubs.toList(),
          sdcards = sdcards.toList(),
          held = held,
          // A simulator's request for a font is this launcher's to answer, not the host's.
          onEvent = { device, event ->
            if (host.fonts?.onEvent(event) != true) onEvent(device, event)
          },
          closedFlag = closed,
          maxStarts = AppSimulatorLaunch.MAX_STARTS,
        )
      session.set(created)
      try {
        for (i in eager) created.ensure(apps[i])
      } catch (e: Throwable) {
        created.close()
        throw e
      }
      return created
    } catch (e: Throwable) {
      hubs.forEach { it.close() }
      sdcards.forEach { it.deleteRecursively() }
      held.forEach { runCatching { it.close() } }
      throw e
    }
  }

  /**
   * Robolectric pointed at a provisioned directory, offline, only when it holds [sdk]'s own
   * `android-all` (a directory with another level's would leave the simulator unable to start);
   * otherwise nothing, and Robolectric resolves the jar through Maven as it does by default.
   */
  internal fun robolectricProperties(
    environment: Environment,
    host: AppSimulatorHost,
    sdk: Int,
  ): Map<String, String> =
    offlineProperties(
      host.robolectricDepsDir?.absoluteFile?.takeIf(File::isDirectory) ?: robolectricDepsDir(),
      RobolectricAndroidAll.fileName(environment.robolectricJars, sdk),
    )

  /**
   * Robolectric's own Maven repository, where its resolver finds `android-all` when no provisioned
   * directory is named: read-only to a sandboxed simulator, which has no network to download it.
   */
  internal fun robolectricMavenDir(): File? =
    (System.getProperty(MAVEN_REPO_PROPERTY)?.let(::File)
        ?: File(System.getProperty("user.home") ?: ".", ".m2/repository"))
      .absoluteFile
      .resolve("org/robolectric")
      .takeIf { it.isDirectory }

  /** The repository [robolectricMavenDir] (its `org/robolectric`) is in. Pure, for tests. */
  internal fun mavenRepository(robolectricDir: File): File = robolectricDir.parentFile.parentFile

  /** Robolectric's local Maven repository, else `user.home`'s `.m2/repository`. */
  internal const val MAVEN_REPO_PROPERTY: String = "maven.repo.local"

  /** Offline properties for [dir] when it holds [fileName]; none otherwise. Pure, for tests. */
  internal fun offlineProperties(dir: File?, fileName: String?): Map<String, String> =
    if (dir != null && fileName != null && File(dir, fileName).isFile) {
      mapOf("robolectric.offline" to "true", "robolectric.dependency.dir" to dir.absolutePath)
    } else {
      emptyMap()
    }

  /** A jailed JVM's pid as its device sees it (the simulator's `AppProcesses.PID_PROPERTY`). */
  internal const val PROPERTY_PID: String = "composeai.simulator.pid"

  /** The first pid a session's jailed JVMs are given: clear of a jail's own few. */
  internal const val JAIL_FIRST_PID: Int = 1000

  /** `composeai.simulator.autoSurfaces`: `false` adds none of a Wear app's widgets or sources. */
  internal const val PROPERTY_AUTO_SURFACES: String = "composeai.simulator.autoSurfaces"

  /**
   * Whether [device] is a watch whose [apk] has complication data sources or Wear Widgets, which
   * its system UI puts on the face and in the carousel at launch: it gets that system UI, as
   * `android-simulator` gives it, unless [launch] turned the default off.
   */
  internal fun showsWearSurfaces(
    launch: AppSimulatorLaunch,
    device: AppSimulatorDevice,
    apk: File,
  ) =
    device.formFactor == "wear" &&
      launch.properties[PROPERTY_AUTO_SURFACES] != "false" &&
      ApkPackage.hasWearSurfaces(apk)

  /** [device]'s JVM command line. Pure, for tests. */
  internal fun command(
    environment: Environment,
    launch: AppSimulatorLaunch,
    device: AppSimulatorDevice,
    apk: File,
    classes: File,
    hubAddress: String?,
    robolectricProperties: Map<String, String>,
    physicalMemoryBytes: Long? = physicalMemoryBytes(),
    deviceProperties: Map<String, String> = emptyMap(),
    pluginJars: List<File> = SimulatorJvm.resolvePluginJars(launch.plugins),
    libraryPath: List<String> = emptyList(),
  ): List<String> {
    val props =
      properties(launch, device, apk, hubAddress, robolectricProperties, deviceProperties)
        .toMutableMap()
    val explicitDex =
      props["composeai.simulator.dexTranslator"]
        ?: System.getProperty("composeai.simulator.dexTranslator")
        ?: System.getenv("ANDROID_SIMULATOR_DEX_TRANSLATOR")
    val lazyDex =
      when {
        explicitDex.equals("apksim", ignoreCase = true) -> true
        explicitDex.equals("dex2jar", ignoreCase = true) -> false
        else -> launch.sdkOf(device) == 37 && classes.absoluteFile == apk.absoluteFile
      }
    if (lazyDex) {
      props["composeai.simulator.dexTranslator"] = "apksim"
      (System.getProperty("composeai.simulator.dexTranslator.computeFrames")
          ?: System.getenv("ANDROID_SIMULATOR_DEX_COMPUTE_FRAMES"))
        ?.let { props.putIfAbsent("composeai.simulator.dexTranslator.computeFrames", it) }
      (System.getProperty("composeai.simulator.dexTranslator.cacheDir")
          ?: System.getenv("ANDROID_SIMULATOR_DEX_CACHE_DIR"))
        ?.let { props.putIfAbsent("composeai.simulator.dexTranslator.cacheDir", it) }
      (System.getProperty("composeai.simulator.dexTranslator.pretranslate")
          ?: System.getenv("ANDROID_SIMULATOR_DEX_PRETRANSLATE"))
        ?.let { props.putIfAbsent("composeai.simulator.dexTranslator.pretranslate", it) }
      props.putIfAbsent("composeai.simulator.dexTranslator.androidJar", environment.androidJar.path)
      val singleShadow =
        props["composeai.simulator.singleShadowMap"]
          ?: System.getProperty("composeai.simulator.singleShadowMap")
          ?: System.getenv("ANDROID_SIMULATOR_SINGLE_SHADOW_MAP")
      if (singleShadow == null) {
        props["composeai.simulator.singleShadowMap"] = "true"
      } else {
        props.putIfAbsent("composeai.simulator.singleShadowMap", singleShadow)
      }
    }
    (System.getProperty("composeai.simulator.standbyWarmup")
        ?: System.getenv("ANDROID_SIMULATOR_STANDBY_WARMUP"))
      ?.let { props.putIfAbsent("composeai.simulator.standbyWarmup", it) }
    return SimulatorJvm.command(
      java = environment.java,
      classpath =
        environment.simulatorJars +
          pluginJars +
          environment.robolectricJars +
          environment.androidJar,
      apk = apk,
      classes =
        if (lazyDex && classes.absoluteFile == apk.absoluteFile) emptyList() else listOf(classes),
      robolectricJvmArgs = SimulatorJvm.ROBOLECTRIC_JVM_ARGS,
      properties = props,
      maxHeap = launch.maxHeap ?: SimulatorJvm.defaultMaxHeap(physicalMemoryBytes),
      // A launch's own java.library.path wins: it is a property, after this on the command line.
      libraryPath = libraryPath,
      headless = true,
    )
  }

  /**
   * [device]'s JVM's system properties, for [apk] (read for its manifest's choices, wherever the
   * JVM is given it). Pure, for tests.
   */
  internal fun properties(
    launch: AppSimulatorLaunch,
    device: AppSimulatorDevice,
    apk: File,
    hubAddress: String?,
    robolectricProperties: Map<String, String>,
    deviceProperties: Map<String, String> = emptyMap(),
  ): Map<String, String> =
    SimulatorJvm.baseProperties(
        launch.sdkOf(device),
        launch.setups[device]?.qualifiers ?: device.qualifiers,
        device.formFactor,
      )
      .apply {
        launch.setups[device]?.preset?.let { put(SimulatorJvm.PROPERTY_DEVICE_PRESET, it) }
        put(SimulatorJvm.PROPERTY_CONTROL, "stdio")
        put(SimulatorJvm.PROPERTY_SHOW_AGENT, "false")
        val paired = device == AppSimulatorDevice.WATCH && hubAddress != null
        (if (paired) SimulatorJvm.pairedWatchNetwork(launch.network) else launch.network)?.let {
          put(SimulatorJvm.PROPERTY_NETWORK, it)
        }
        // A background app or secondary process has no screen of its own: the app on screen
        // is the one whose widgets and sources the watch shows.
        val background = deviceProperties[SimulatorJvm.PROPERTY_DEVICE_BACKGROUND] == "true"
        if (launch.launcher || (!background && showsWearSurfaces(launch, device, apk))) {
          put(SimulatorJvm.PROPERTY_LAUNCHER, "true")
        }
        if (
          !background &&
            (device == AppSimulatorDevice.PHONE || device == AppSimulatorDevice.GLIMMER)
        ) {
          val projected = ApkPackage.projectedActivity(apk)
          if (projected != null) {
            if (device == AppSimulatorDevice.GLIMMER) {
              put(SimulatorJvm.PROPERTY_LAUNCH_ACTIVITY, projected)
            } else {
              put(SimulatorJvm.PROPERTY_PROJECTED_GLASSES, "true")
            }
          }
        }
        launch.webview?.let { put(SimulatorJvm.PROPERTY_WEBVIEW, it) }
        hubAddress?.let { putAll(SimulatorJvm.dataLayerProperties(it, device.id)) }
        putAll(deviceProperties)
        putAll(launch.properties)
        putAll(robolectricProperties)
      }

  /** The [AppSimulatorPool.Key] of [device]'s JVM in [launch]. */
  internal fun poolKey(
    launch: AppSimulatorLaunch,
    device: AppSimulatorDevice,
  ): AppSimulatorPool.Key =
    AppSimulatorPool.Key(device, launch.sdkOf(device), launch.webview, launch.maxHeap)

  /**
   * Whether a JVM reads the system property [name] as its sandbox is built, before a pooled one has
   * its app: a launch that sets one itself is not given a pooled JVM.
   */
  internal fun fixedWhenPooled(name: String): Boolean =
    name.startsWith("robolectric.") ||
      name in
        setOf(
          SimulatorJvm.PROPERTY_FORM_FACTOR,
          SimulatorJvm.PROPERTY_WEBVIEW,
          SimulatorJvm.PROPERTY_CONTROL,
          SimulatorJvm.PROPERTY_POOLED,
          // Plugins are discovered and their shadows installed as the sandbox is built.
          SimulatorJvm.PROPERTY_DISABLE_PLUGINS,
          // InvokeDynamicSupport reads this into a static final field during pooled warmup.
          "composeai.simulator.singleShadowMap",
          "composeai.simulator.image",
          "composeai.simulator.instrument",
          "java.io.tmpdir",
          "user.home",
        )

  /**
   * A pooled JVM's command line, for [key]: what [command] starts with, without the app, its
   * device's defaults and the properties every launch of [key] has. Pure, for tests.
   */
  internal fun pooledCommand(
    environment: Environment,
    key: AppSimulatorPool.Key,
    robolectricProperties: Map<String, String>,
    jailProperties: Map<String, String>,
    physicalMemoryBytes: Long? = physicalMemoryBytes(),
  ): List<String> =
    SimulatorJvm.pooledCommand(
      java = environment.java,
      classpath = environment.simulatorJars + environment.robolectricJars + environment.androidJar,
      robolectricJvmArgs = SimulatorJvm.ROBOLECTRIC_JVM_ARGS,
      properties =
        SimulatorJvm.baseProperties(key.sdk, key.device.qualifiers, key.device.formFactor).apply {
          put(SimulatorJvm.PROPERTY_CONTROL, "stdio")
          put(SimulatorJvm.PROPERTY_SHOW_AGENT, "false")
          key.webview?.let { put(SimulatorJvm.PROPERTY_WEBVIEW, it) }
          putAll(jailProperties)
          putAll(robolectricProperties)
          if (useLazyApksimDex(key.sdk)) {
            val singleShadow =
              this["composeai.simulator.singleShadowMap"]
                ?: System.getProperty("composeai.simulator.singleShadowMap")
                ?: System.getenv("ANDROID_SIMULATOR_SINGLE_SHADOW_MAP")
            put("composeai.simulator.singleShadowMap", singleShadow ?: "true")
          }
        },
      maxHeap = key.maxHeap ?: SimulatorJvm.defaultMaxHeap(physicalMemoryBytes),
      headless = true,
    )

  /**
   * Where a pooled jail reads host builds of native libraries: [host]'s provisioned directory and
   * the aliases made from it, bound before any app's are known.
   */
  internal fun nativeRoots(host: AppSimulatorHost): List<File> {
    val dir = host.hostNativesDir?.absoluteFile ?: return emptyList()
    // Made now if need be: aliases made at a launch must land in what the jail already binds.
    val aliases = File(cacheRoot(host).parentFile, "host-natives").absoluteFile.also(File::mkdirs)
    return listOf(dir, aliases)
  }

  /**
   * [app] on [jvm], a pooled JVM: its files linked into the jail's slot, its network set up, and
   * the bind line sent. The JVM's output is read from here on as any launch's.
   */
  /** Pure helper for [bindPooled]: builds the bind line for a pooled JVM (jailed or unjailed). */
  internal fun pooledBindLine(
    environment: Environment,
    launch: AppSimulatorLaunch,
    device: AppSimulatorDevice,
    apk: File,
    classes: File,
    apkIn: File,
    classesIn: File?,
    robolectricProperties: Map<String, String>,
    extraDeviceProperties: Map<String, String>,
    libraryPath: List<String>,
    dexCacheDir: File? = null,
    hubAddress: String? = null,
  ): String {
    val lazyApksimDex = classes.absoluteFile == apk.absoluteFile
    val lazyDexProperties =
      if (lazyApksimDex) {
        buildMap {
          put("composeai.simulator.dexTranslator", "apksim")
          put("composeai.simulator.dexTranslator.androidJar", environment.androidJar.path)
          (System.getProperty("composeai.simulator.dexTranslator.computeFrames")
              ?: System.getenv("ANDROID_SIMULATOR_DEX_COMPUTE_FRAMES"))
            ?.let { put("composeai.simulator.dexTranslator.computeFrames", it) }
          (dexCacheDir?.path
              ?: System.getProperty("composeai.simulator.dexTranslator.cacheDir")
              ?: System.getenv("ANDROID_SIMULATOR_DEX_CACHE_DIR"))
            ?.let { put("composeai.simulator.dexTranslator.cacheDir", it) }
          (System.getProperty("composeai.simulator.dexTranslator.pretranslate")
              ?: System.getenv("ANDROID_SIMULATOR_DEX_PRETRANSLATE"))
            ?.let { put("composeai.simulator.dexTranslator.pretranslate", it) }
        }
      } else {
        emptyMap()
      }
    val properties =
      properties(
        launch,
        device,
        apk,
        hubAddress = hubAddress,
        robolectricProperties,
        extraDeviceProperties + lazyDexProperties,
      )
    val bindClasses = if (lazyApksimDex || classesIn == null) emptyList() else listOf(classesIn)
    return SimulatorJvm.bindLine(apkIn, bindClasses, properties, libraryPath)
  }

  private fun bindPooled(
    jvm: AppSimulatorPool.Jvm,
    app: AppSimulatorApp,
    environment: Environment,
    launch: AppSimulatorLaunch,
    device: AppSimulatorDevice,
    apk: File,
    classes: File,
    robolectricProperties: Map<String, String>,
    deviceProperties: Map<String, String>,
    restore: File?,
    face: File?,
    libraryPath: List<String>,
    network: AppSimulatorNetwork?,
    dexPackDir: File? = null,
    hubAddress: String? = null,
  ): DeviceProcess {
    val jail = jvm.jail
    try {
      val slot = jail?.slot
      val lazyApksimDex = classes.absoluteFile == apk.absoluteFile
      val apkIn = slot?.let { SlotFiles.link(apk, File(it, "app.apk")) } ?: apk
      // A Watch Face Format face the runtime installs and draws, from the slot.
      val faceIn = face?.let { f -> slot?.let { SlotFiles.link(f, File(it, "face.apk")) } ?: f }
      val classesIn =
        if (lazyApksimDex) null
        else slot?.let { SlotFiles.link(classes, File(it, "classes.jar")) } ?: classes
      val dexCacheIn =
        if (lazyApksimDex) {
          dexPackDir?.let { dir ->
            slot?.let { SlotFiles.linkTree(dir, File(it, "dex-cache")) } ?: dir
          }
        } else null
      val restoreIn = restore?.let { dir ->
        slot?.let { SlotFiles.linkTree(dir, File(it, "restore")) } ?: dir
      }
      val mavenDir =
        if (jail != null && robolectricProperties.isEmpty()) robolectricMavenDir() else null
      val extraDeviceProperties =
        deviceProperties +
          (faceIn?.let { mapOf(SimulatorJvm.PROPERTY_WFF_APKS to it.path) } ?: emptyMap()) +
          (restoreIn?.let { mapOf(RESTORE_DATA_PROPERTY to it.path) } ?: emptyMap()) +
          jail?.properties.orEmpty() +
          (mavenDir?.let { mapOf(MAVEN_REPO_PROPERTY to mavenRepository(it).path) } ?: emptyMap()) +
          (jail?.bindNetwork(network ?: AppSimulatorNetwork.None) ?: emptyMap())
      val process = DeviceProcess(app, jvm.process, jail, stderr = jvm.stderr)
      process.send(
        pooledBindLine(
          environment = environment,
          launch = launch,
          device = device,
          apk = apk,
          classes = classes,
          apkIn = apkIn,
          classesIn = classesIn,
          robolectricProperties = robolectricProperties,
          extraDeviceProperties = extraDeviceProperties,
          libraryPath = libraryPath,
          dexCacheDir = dexCacheIn,
          hubAddress = hubAddress,
        ),
      )
      return process
    } catch (e: Throwable) {
      runCatching { jvm.process.destroyForcibly() }
      jail?.let { runCatching { it.close() } }
      throw e
    }
  }

  /**
   * The host builds for [apk] at [sdk] from [host]'s provisioned directory; none without one. A
   * failure to read it costs the app its native code, never the launch.
   */
  /**
   * [libraryNatives], with the font cache's property when [AppSimulatorHost.fonts] is set. The
   * cache itself is bound into a jail beside them ([fontReads]), never put on the library path. A
   * launch whose [properties] name its own `java.library.path` gets none of them, as the CLI's
   * `-Djava.library.path` does: neither host builds nor the bionic route, whose libraries
   * `SoLoaderHost` would otherwise load ahead of the ones that path names.
   */
  internal fun hostNatives(
    host: AppSimulatorHost,
    apk: File,
    sdk: Int,
    properties: Map<String, String>,
  ): HostNatives.Resolution {
    val natives =
      if (OWN_LIBRARY_PATH in properties) HostNatives.Resolution.NONE
      else libraryNatives(host, apk, sdk)
    val fonts = host.fonts ?: return natives
    return HostNatives.Resolution(
      natives.dirs,
      natives.properties + (GoogleFonts.PROPERTY to fonts.dir.absolutePath),
      natives.served,
    )
  }

  /** A launch property that sets the simulator's library path itself. */
  private const val OWN_LIBRARY_PATH = "java.library.path"

  /** The font cache a jail reads, made now so there is something to bind. */
  internal fun fontReads(host: AppSimulatorHost): List<File> =
    listOfNotNull(host.fonts?.dir?.absoluteFile?.also(File::mkdirs))

  private fun libraryNatives(host: AppSimulatorHost, apk: File, sdk: Int): HostNatives.Resolution {
    val log: (String) -> Unit = { System.err.println("app-simulator: $it") }
    // A React Native APK's own libraries as they are, in the ELF loader.
    elfReactNatives(host, apk, log = log)?.let {
      return it
    }
    // A React Native APK's own x86_64 libraries, readied for glibc, in place of host builds.
    bionicNatives(host, apk, log = log)?.let {
      return it
    }
    val dir = host.hostNativesDir?.absoluteFile
    // A library aliased under the APK's own load name goes beside the converted-APK cache, where
    // the CLI keeps its host natives (`<cache>/composeai/host-natives`).
    val aliases = File(cacheRoot(host).parentFile, "host-natives")
    val libraries =
      dir?.let {
        runCatching {
            HostNatives.fromDirectory(
              it,
              apk,
              sdk,
              aliasRoot = aliases,
              ownJna = ElfLoader.runsJna(apk, bundled = elfSidecar(host)),
              log = log,
            )
          }
          .getOrDefault(HostNatives.Resolution.NONE)
      } ?: HostNatives.Resolution.NONE
    // A Flutter debug APK's engine: the distribution's shim, over the provisioned Linux engine.
    val flutter =
      dir?.let {
        runCatching { FlutterEngines.resolve(apk, it, host.home ?: distribution(), log) }
          .getOrDefault(HostNatives.Resolution.NONE)
      } ?: HostNatives.Resolution.NONE
    // The APK's other x86_64 libraries (its own C or C++), readied for glibc beside them. Never
    // Flutter's Android engine, which needs the device's GPU drivers: it runs as the host engine
    // above or not at all.
    val isFlutter = runCatching {
      ZipFile(apk).use { FlutterEngines.engineEntry(it) != null }
    }
      .getOrDefault(false)
    val skip = libraries.served + flutter.served
    val engine = if (isFlutter) setOf(FlutterEngines.LIBRARY) else emptySet()
    // The ELF loader runs them as they are; without it, the bionic route.
    val rest =
      elfNatives(host, apk, skip, engine, log = log)
        ?: restNatives(host, apk, skip = skip + engine, log = log)
        ?: HostNatives.Resolution.NONE
    val hosted = if (flutter.dirs.isEmpty()) libraries else flutter + libraries
    return hosted + rest
  }

  /**
   * The bionic route (`docs/design/SIMULATOR_BIONIC.md`) for [apk], as the CLI takes it: a React
   * Native APK's own x86_64 libraries, readied against the distribution's `lib-bionic/` stand-ins
   * into a directory beside the converted-APK cache, under the host-natives root a pooled jail
   * already binds ([nativeRoots]). Null when the APK does not take the route (not React Native, not
   * Linux x86_64, no stand-ins) or it could not be readied, which costs the app its native code,
   * never the launch.
   */
  internal fun bionicNatives(
    host: AppSimulatorHost,
    apk: File,
    env: (String) -> String? = System::getenv,
    log: (String) -> Unit = { System.err.println("app-simulator: $it") },
    platform: String? = HostNatives.currentPlatformToken(),
  ): HostNatives.Resolution? {
    val standIns =
      BionicLibraries.standInsFor(apk, env, bundled = { bionicSidecar(host) }, platform)
        ?: return null
    return readied(host, apk, standIns, emptySet(), log, platform)
  }

  /**
   * The bionic route's second use, as the CLI takes it: the libraries of [apk] no host build stands
   * in for ([skip], file names), an app's own C or C++, readied as [bionicNatives] readies a React
   * Native APK's, to load beside the host builds. Null when there are none, the route is off
   * (`ANDROID_SIMULATOR_BIONIC` names stand-ins, which [bionicNatives] then uses for every
   * library), the host is not Linux x86_64 or the distribution has no stand-ins.
   */
  internal fun restNatives(
    host: AppSimulatorHost,
    apk: File,
    skip: Set<String>,
    env: (String) -> String? = System::getenv,
    log: (String) -> Unit = { System.err.println("app-simulator: $it") },
    platform: String? = HostNatives.currentPlatformToken(),
  ): HostNatives.Resolution? {
    val standIns =
      BionicLibraries.standInsForRest(env, bundled = { bionicSidecar(host) }, platform)
        ?: return null
    return readied(host, apk, standIns, skip, log, platform)
  }

  /**
   * [elfNatives] for a React Native APK alone, whose libraries then all run in the loader, with no
   * host builds beside them. Null when the launch does without the loader
   * ([ElfLoader.reactNativeLoaderFor]).
   */
  internal fun elfReactNatives(
    host: AppSimulatorHost,
    apk: File,
    env: (String) -> String? = System::getenv,
    log: (String) -> Unit = { System.err.println("app-simulator: $it") },
    platform: String? = HostNatives.currentPlatformToken(),
  ): HostNatives.Resolution? {
    ElfLoader.reactNativeLoaderFor(apk, env, elfSidecar(host), log, platform) ?: return null
    return elfNatives(host, apk, emptySet(), emptySet(), env, log, platform)
  }

  /** The distribution's ELF loader, when it has one. */
  private fun elfSidecar(host: AppSimulatorHost): () -> File? = {
    (host.home ?: distribution())?.let { File(it, ElfLoader.SIDECAR) }?.takeIf(File::isDirectory)
  }

  /**
   * The ELF loader's route (`docs/design/SIMULATOR_NATIVE_LIBRARIES.md`), as the CLI takes it: the
   * libraries of [apk] no host build stands in for ([skip], file names), less [exclude], readied
   * under the host-natives root. The readied directory goes on the library path only so that a jail
   * binds it ([nativeRoots]): its libraries are in a directory below, where the JVM does not look.
   * Null when the launch does without the loader ([ElfLoader.loaderFor]) or there are none.
   */
  internal fun elfNatives(
    host: AppSimulatorHost,
    apk: File,
    skip: Set<String>,
    exclude: Set<String>,
    env: (String) -> String? = System::getenv,
    log: (String) -> Unit = { System.err.println("app-simulator: $it") },
    platform: String? = HostNatives.currentPlatformToken(),
  ): HostNatives.Resolution? {
    val loader = ElfLoader.loaderFor(apk, env, elfSidecar(host), log, platform) ?: return null
    val dir =
      try {
        ElfLoader.prepare(
          apk,
          loader,
          File(cacheRoot(host).parentFile, "host-natives"),
          log = log,
          platform = platform,
          skip = skip,
          exclude = exclude,
          standIns = bionicSidecar(host),
        )
      } catch (e: Exception) {
        log("elf loader: could not ready ${apk.name}'s libraries: $e")
        null
      } ?: return null
    return HostNatives.Resolution(listOf(dir.absoluteFile), ElfLoader.properties(dir))
  }

  /** The distribution's `lib-bionic/` stand-ins, when it has them. */
  private fun bionicSidecar(host: AppSimulatorHost): File? =
    (host.home ?: distribution())
      ?.let { File(it, BionicLibraries.SIDECAR) }
      ?.takeIf(File::isDirectory)

  /** [apk]'s libraries readied against [standIns] under the host-natives root, or null. */
  private fun readied(
    host: AppSimulatorHost,
    apk: File,
    standIns: File,
    skip: Set<String>,
    log: (String) -> Unit,
    platform: String?,
  ): HostNatives.Resolution? {
    val dir =
      try {
        BionicLibraries.prepare(
          apk,
          standIns,
          File(cacheRoot(host).parentFile, "host-natives"),
          log = { log(it) },
          platform = platform,
          skip = skip,
        )
      } catch (e: Exception) {
        log("bionic: could not ready ${apk.name}'s libraries: $e")
        null
      } ?: return null
    return HostNatives.Resolution(listOf(dir.absoluteFile), BionicLibraries.properties(dir))
  }

  private operator fun HostNatives.Resolution.plus(
    other: HostNatives.Resolution,
  ): HostNatives.Resolution =
    HostNatives.Resolution(
      dirs + other.dirs,
      HostNatives.joinProperties(properties, other.properties),
      served + other.served,
    )

  /**
   * [natives]' directories ahead of this JVM's default `java.library.path`, so the system's
   * libraries still load. Empty when there are none, leaving the JVM's default as it is. Pure, for
   * tests.
   */
  internal fun libraryPath(
    natives: HostNatives.Resolution,
    default: String? = System.getProperty("java.library.path"),
  ): List<String> =
    if (natives.dirs.isEmpty()) emptyList()
    else
      natives.dirs.map { it.absolutePath } +
        default.orEmpty().split(File.pathSeparator).filter { it.isNotEmpty() }

  /**
   * What joins an app to its device's other apps, as the CLI's `--install`: the bus they talk over,
   * their APKs (each reads the others' manifests), the `/sdcard` they share, and, for all but the
   * app on screen, a start in the background with no activity. Pure, for tests.
   */
  internal fun deviceBusProperties(
    busAddress: String,
    peers: List<File>,
    sdcard: File,
    background: Boolean,
    oneProcess: Boolean = false,
  ): Map<String, String> =
    LaunchManifest.Bus(busAddress, peers, sdcard, background, oneProcess).properties()

  /**
   * What makes a JVM one of an app's processes: all of them ([processes], its default one first),
   * this one's name ([process], null for the default one), and the data directory they share. Pure,
   * for tests.
   */
  internal fun processProperties(
    processes: List<String>,
    process: String?,
    data: File,
  ): Map<String, String> = LaunchManifest.Processes(processes, process, data).properties()

  /**
   * [apk]'s processes beyond its default one, each a JVM of its own; refused when it declares more
   * than [maxProcesses] in all. Pure, for tests.
   */
  internal fun otherProcesses(apk: File, maxProcesses: Int): List<String> {
    val all = ApkPackage.processes(apk)
    require(all.size <= maxProcesses) {
      "${apk.name} declares ${all.size} processes, more than the $maxProcesses a launch allows: " +
        "run it with oneProcess"
    }
    return all.drop(1)
  }

  /** [apk]'s package, from its binary manifest; the file's name when it has none to read. */
  private fun packageOf(apk: File): String = ApkPackage.name(apk) ?: apk.nameWithoutExtension

  private fun physicalMemoryBytes(): Long? =
    (java.lang.management.ManagementFactory.getOperatingSystemMXBean()
        as? com.sun.management.OperatingSystemMXBean)
      ?.totalMemorySize

  /**
   * [command] as the line sent, with [id] as its correlation id: written last, so an `id` the
   * caller left in the command can never stand in for it and misroute the reply. Pure, for tests.
   */
  internal fun commandLine(id: Long, command: JsonObject): String =
    JsonObject(command + ("id" to JsonPrimitive(id))).toString()

  /**
   * Which app [device] shows after [event] from [app]'s JVM: the app a `foreground` event puts on
   * screen (`onScreen: true`); otherwise unchanged. Pure, for tests.
   */
  internal fun screenAfter(app: AppSimulatorApp, event: JsonObject): AppSimulatorApp? = app.takeIf {
    (event["event"] as? JsonPrimitive)?.contentOrNull == "foreground" &&
      (event["onScreen"] as? JsonPrimitive)?.booleanOrNull == true
  }

  /**
   * One app's JVM: its control channel, replies matched by id, events passed on. Events reach
   * [onEvent] on a thread of their own, in order, never on the reader that completes replies: a
   * host may answer an event with a [command] to the same app.
   */
  internal class DeviceProcess(
    val app: AppSimulatorApp,
    val process: Process,
    /** The jail [process] runs in, closed once it has exited. */
    private val jail: Closeable? = null,
    /** A pooled JVM's stderr, already being read since it started; null reads it from [start]. */
    stderr: StderrTail? = null,
  ) {
    private val writer =
      BufferedWriter(OutputStreamWriter(process.outputStream, StandardCharsets.UTF_8))
    private val pending = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
    private val readsStderr = stderr == null
    private val stderr = stderr ?: StderrTail(STDERR_LINES)
    /** The kernel's out-of-memory kill counts when this JVM started, to tell its death apart. */
    private val oomAtStart = OomCounters.read()
    val ready = CompletableFuture<Unit>()
    private val name = "${app.device.id}/${app.packageName}"

    /** Told each event first, on the reader, before any later reply: the session's screens. */
    @Volatile var track: (JsonObject) -> Unit = {}

    /** Told each event after [track], on [events]. */
    @Volatile var onEvent: (JsonObject) -> Unit = {}

    // Bounded: an app that sends events faster than the host handles them loses the newest.
    private val events =
      java.util.concurrent.ThreadPoolExecutor(
        1,
        1,
        0L,
        TimeUnit.MILLISECONDS,
        java.util.concurrent.LinkedBlockingQueue(MAX_QUEUED_EVENTS),
        { runnable -> Thread(runnable, "app-simulator-$name-events").apply { isDaemon = true } },
        java.util.concurrent.ThreadPoolExecutor.DiscardPolicy(),
      )

    fun start() {
      daemon("app-simulator-$name-out") {
        val fits =
          process.inputStream.use {
            BoundedLines.read(it, MAX_CONTROL_LINE_BYTES, truncate = false, onLine = ::onLine)
          }
        // A control line longer than any reply: not the simulator's, so not a simulator to keep.
        if (!fits) {
          process.descendants().forEach { it.destroyForcibly() }
          process.destroyForcibly()
        }
        val ended =
          IllegalStateException(
            if (fits)
              "the $name simulator exited (${exit()})" + (death()?.let { ": ${it.reason}" } ?: "")
            else
              "the $name simulator sent a line over $MAX_CONTROL_LINE_BYTES bytes, and was ended",
          )
        pending.values.forEach { it.completeExceptionally(ended) }
        pending.clear()
        ready.completeExceptionally(ended)
      }
      if (readsStderr) {
        daemon("app-simulator-$name-err") {
          process.errorStream.use {
            BoundedLines.read(it, STDERR_LINE_BYTES, truncate = true) { line -> stderr.add(line) }
          }
        }
      }
    }

    /** Writes [line] to the JVM's stdin: a pooled JVM's bind line, before any command. */
    fun send(line: String) {
      synchronized(writer) {
        writer.write(line)
        writer.newLine()
        writer.flush()
      }
    }

    // Its output closes a moment before its jail reports the exit status: wait for that, briefly,
    // so the error says how it ended (a signal, the out-of-memory killer) rather than only that it
    // went quiet.
    private fun exit(): String =
      if (!process.waitFor(EXIT_WAIT_SECONDS, TimeUnit.SECONDS)) "its output closed"
      else "exit ${process.exitValue()}"

    private fun onLine(line: String) {
      val trimmed = line.trim()
      if (!trimmed.startsWith("{")) return
      val obj = runCatching { JSON.parseToJsonElement(trimmed).jsonObject }.getOrNull() ?: return
      val id = (obj["id"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()
      if (id != null && obj.containsKey("ok")) {
        pending.remove(id)?.complete(obj)
        return
      }
      if (!obj.containsKey("event")) return
      val event = (obj["event"] as? JsonPrimitive)?.contentOrNull
      // A pooled JVM's, before its app was bound: not the app's.
      if (event == SimulatorJvm.EVENT_POOLED) return
      if (event == "ready") ready.complete(Unit)
      runCatching { track(obj) }
      events.execute { runCatching { onEvent(obj) } }
    }

    fun command(id: Long, command: JsonObject, timeoutMillis: Long): JsonElement? {
      check(process.isAlive) { "the $name simulator is not running" }
      val future = CompletableFuture<JsonObject>()
      pending[id] = future
      val line = commandLine(id, command)
      try {
        synchronized(writer) {
          writer.write(line)
          writer.newLine()
          writer.flush()
        }
      } catch (e: java.io.IOException) {
        pending.remove(id)
        throw IllegalStateException("the $name simulator is not accepting commands", e)
      }
      val cmd = (command["cmd"] as? JsonPrimitive)?.contentOrNull ?: "command"
      val reply =
        try {
          future.get(timeoutMillis, TimeUnit.MILLISECONDS)
        } catch (_: TimeoutException) {
          pending.remove(id)
          throw IllegalStateException("$cmd on $name timed out after ${timeoutMillis}ms")
        } catch (e: ExecutionException) {
          throw (e.cause as? IllegalStateException) ?: IllegalStateException("${e.cause}")
        }
      if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
        val error = (reply["error"] as? JsonPrimitive)?.contentOrNull ?: "unknown error"
        throw IllegalStateException("$cmd on $name: $error")
      }
      return reply["result"]
    }

    fun stderrTail(): List<String> = stderr.lines()

    /** Why this JVM ended, once it has; null while it runs. */
    fun death(): ProcessDeath? {
      if (process.isAlive) return null
      return ProcessDeath.describe(
        process.exitValue(),
        oomAtStart,
        OomCounters.read(),
        stderrTail(),
      )
    }

    fun pids(): List<Long> = listOf(process.pid()) + process.descendants().map { it.pid() }.toList()

    fun signal(sig: String) {
      if (!process.isAlive) return
      runCatching {
        ProcessBuilder(listOf("kill", "-$sig") + pids().map { it.toString() })
          .redirectErrorStream(true)
          .start()
          .waitFor(5, TimeUnit.SECONDS)
      }
    }

    fun close() {
      events.shutdown()
      signal("CONT")
      runCatching { synchronized(writer) { writer.close() } }
      // Closing stdin ends the simulator; whatever outlives a grace is killed with its children.
      if (
        !runCatching { process.waitFor(CLOSE_GRACE_SECONDS, TimeUnit.SECONDS) }.getOrDefault(false)
      ) {
        process.descendants().forEach { it.destroyForcibly() }
        process.destroyForcibly()
        // Gone before its jail is deleted, so nothing is still writing there as that happens.
        runCatching { process.waitFor(CLOSE_GRACE_SECONDS, TimeUnit.SECONDS) }
      }
      jail?.let { runCatching { it.close() } }
    }
  }

  internal class Session(
    override val apps: List<AppSimulatorApp>,
    /** The apps started with the launch, by [ensure]: the session lives while they do. */
    launched: List<AppSimulatorApp>,
    /** Starts [AppSimulatorApp]'s JVM: an install that waited to be needed, or one that exited. */
    private val launchApp: (AppSimulatorApp) -> DeviceProcess,
    /** Devices that start only when asked ([startDevice]). */
    deferred: Set<AppSimulatorDevice> = emptySet(),
    /** What starts with each deferred device: its launch app, and its eager installs. */
    private val deviceStarts: Map<AppSimulatorDevice, List<AppSimulatorApp>> = emptyMap(),
    /** Sets a deferred device's setup before it starts. */
    private val setSetup: (AppSimulatorDevice, AppSimulatorDeviceSetup) -> Unit = { _, _ -> },
    private val buses: Map<AppSimulatorDevice, DataLayerHub>,
    private val hubs: List<DataLayerHub>,
    private val sdcards: List<File>,
    private val held: List<Closeable>,
    private val onEvent: (AppSimulatorDevice, JsonObject) -> Unit,
    /** Shared with the launch's starts, which check it before taking a hold or starting a JVM. */
    private val closedFlag: java.util.concurrent.atomic.AtomicBoolean,
    /**
     * How many times each app's JVM may be started: a crashing process is not restarted forever.
     */
    private val maxStarts: Int = Int.MAX_VALUE,
  ) : AppSimulatorSession {
    private val starts = ConcurrentHashMap<AppSimulatorApp, Int>()

    /** The apps the session lives while: the launch's, and each started device's. */
    private val launched = java.util.concurrent.CopyOnWriteArrayList(launched)

    /** Deferred devices not started yet. */
    private val waiting: MutableSet<AppSimulatorDevice> =
      ConcurrentHashMap.newKeySet<AppSimulatorDevice>().apply { addAll(deferred) }
    private val pendingStarts = ConcurrentHashMap.newKeySet<AppSimulatorApp>()
    private val ids = AtomicLong(1)
    @Volatile private var paused = false

    private val closed: Boolean
      get() = closedFlag.get()

    /** Orders a start's publishing of its JVM with [close]. */
    private val lifecycle = Any()

    /** Each app's JVM while it has one; an install not yet needed has none. */
    private val processes = ConcurrentHashMap<AppSimulatorApp, DeviceProcess>()

    /**
     * One lock per app, the session's own: callers' equal [AppSimulatorApp]s are different objects,
     * and two of them must not start an app twice.
     */
    private val starting = apps.associateWith { Any() }

    override val devices: List<AppSimulatorDevice> = apps.map { it.device }.distinct()

    /** Each device's app on screen: its first, until a `foreground` event moves it. */
    private val screens =
      ConcurrentHashMap(devices.associateWith { d -> apps.first { it.device == d } })

    /** Wires [process]'s events and starts reading it. */
    private fun run(process: DeviceProcess) {
      val app = process.app
      // A device of several apps tags each event with the app it came from.
      val shared = apps.count { it.device == app.device } > 1
      process.track = { event -> screenAfter(app, event)?.let { screens[app.device] = it } }
      process.onEvent = { event ->
        onEvent(
          app.device,
          if (shared) JsonObject(event + ("app" to JsonPrimitive(app.address))) else event,
        )
      }
      processes[app] = process
      process.start()
      // A JVM that ends before it joins its device's bus leaves the calls held for it unanswered:
      // they fail, as the CLI's do, and the next need starts the app again. After it joined, the
      // hub has already said `bye`, and there is nothing held to fail.
      buses[app.device]?.let { bus ->
        process.process.onExit().thenRun { bus.abandon(app.address) }
      }
    }

    override fun isRunning(app: AppSimulatorApp): Boolean = processes[app]?.process?.isAlive == true

    override fun isStarted(device: AppSimulatorDevice): Boolean =
      device in devices && device !in waiting

    override fun startDevice(device: AppSimulatorDevice, setup: AppSimulatorDeviceSetup?) {
      require(device in devices) { "this session runs ${devices.map { it.id }}, not ${device.id}" }
      synchronized(waiting) {
        if (device !in waiting) return
        check(!closed) { "the session is closed" }
        setup?.let { setSetup(device, it) }
        val starting = deviceStarts[device].orEmpty()
        waiting -= device
        try {
          starting.forEach(::ensure)
        } catch (e: Throwable) {
          waiting += device
          throw e
        }
        this.launched.addAll(starting)
      }
    }

    /** [app], refused while its device waits to be started. */
    private fun started(app: AppSimulatorApp): AppSimulatorApp = app.also {
      check(it.device !in waiting) { "${it.device.id} has not been started" }
    }

    /** [app]'s running JVM, starting it first when it has none or its last one exited. */
    internal fun ensure(app: AppSimulatorApp): DeviceProcess {
      val lock =
        starting[app]
          ?: throw IllegalArgumentException(
            "this session runs ${apps.map { it.packageName }}, not $app",
          )
      processes[app]
        ?.takeIf { it.process.isAlive }
        ?.let {
          return it
        }
      synchronized(lock) {
        processes[app]
          ?.takeIf { it.process.isAlive }
          ?.let {
            return it
          }
        check(!closed) { "the session is closed" }
        val count = starts.merge(app, 1, Int::plus)!!
        check(count <= maxStarts) { "${app.address} was started $maxStarts times; not again" }
        processes.remove(app)?.close()
        val process =
          try {
            launchApp(app)
          } catch (e: Exception) {
            // What the device's bus held for it will never be answered.
            buses[app.device]?.abandon(app.address)
            throw IllegalStateException("${app.address} could not start: ${e.message}", e)
          }
        synchronized(lifecycle) {
          // Closed while it started: it is not the session's to keep.
          if (closed) {
            process.close()
            throw IllegalStateException("the session closed")
          }
          run(process)
        }
        return process
      }
    }

    /**
     * The hub asks for [pkg], an app a call was addressed to that is not on [device]'s bus: true
     * when it is one of this session's and is being started (off the hub's thread: a first start
     * converts its APK).
     */
    fun startOnDemand(device: AppSimulatorDevice, pkg: String): Boolean {
      val app = apps.firstOrNull { it.device == device && it.address == pkg } ?: return false
      if (closed || device in waiting) return false
      // One start in flight per app, however many calls ask for it meanwhile.
      if (!pendingStarts.add(app)) return true
      daemon("app-simulator-start-$pkg") {
        try {
          ensure(app)
        } finally {
          pendingStarts.remove(app)
        }
      }
      return true
    }

    override val alive: Boolean
      get() = launched.all { processes[it]?.process?.isAlive == true }

    override fun onScreen(device: AppSimulatorDevice): AppSimulatorApp =
      screens[device]
        ?: throw IllegalArgumentException(
          "this session runs ${devices.map { it.id }}, not ${device.id}",
        )

    /** Ready once each device's first app, the one it boots on screen, has its activity up. */
    override fun awaitReady(timeoutMillis: Long): Boolean = runCatching {
      val firsts =
        devices.filter(::isStarted).map { d -> processes.getValue(apps.first { it.device == d }) }
      CompletableFuture.allOf(*firsts.map { it.ready }.toTypedArray())
        .get(timeoutMillis, TimeUnit.MILLISECONDS)
      true
    }
      .getOrDefault(false)

    override fun command(
      device: AppSimulatorDevice,
      command: JsonObject,
      timeoutMillis: Long,
    ): JsonElement? = command(onScreen(device), command, timeoutMillis)

    override fun command(
      app: AppSimulatorApp,
      command: JsonObject,
      timeoutMillis: Long,
    ): JsonElement? = ensure(started(app)).command(ids.getAndIncrement(), command, timeoutMillis)

    override fun pids(): List<Long> = processes.values.flatMap { it.pids() }

    override fun pids(app: AppSimulatorApp): List<Long> = processes[app]?.pids().orEmpty()

    override fun pause() {
      processes.values.forEach { it.signal("STOP") }
      paused = true
    }

    override fun resume() {
      if (paused) processes.values.forEach { it.signal("CONT") }
      paused = false
    }

    override fun stderrTail(device: AppSimulatorDevice): List<String> = stderrTail(onScreen(device))

    override fun stderrTail(app: AppSimulatorApp): List<String> =
      processes[app]?.stderrTail().orEmpty()

    override fun death(): ProcessDeath? = processes.values.firstNotNullOfOrNull { it.death() }

    override fun close() {
      synchronized(lifecycle) { closedFlag.set(true) }
      processes.values.forEach { runCatching { it.close() } }
      hubs.forEach { it.close() }
      sdcards.forEach { runCatching { it.deleteRecursively() } }
      held.forEach { runCatching { it.close() } }
    }
  }

  private fun daemon(name: String, body: () -> Unit) =
    Thread({ runCatching(body) }, name).apply {
      isDaemon = true
      start()
    }
}
