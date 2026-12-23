package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import ee.schimke.composeai.cli.simulator.ManifestSignals
import ee.schimke.composeai.cli.simulator.SimulatorSupervisor
import ee.schimke.composeai.cli.simulator.SystemApk
import java.io.File
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * A simulated device that outlives the app on it: `compose-preview android-simulator --adb`. The
 * device is this process — its adb transport, emulator console and gRPC endpoint — and the
 * simulator JVM is what currently runs on it: the system UI alone at first, then whatever `adb
 * install` put there. An install or uninstall swaps the simulator JVM for one booted on the new
 * package, since a Robolectric sandbox is built around one APK; the adb connection stays up across
 * it, as a device's does across an app's process restart.
 *
 * One app at a time: installing a second package replaces the first. An APK that is there for the
 * instrumentation it declares ([ApkRole]), or that has no screen to open, is not an app: it stays
 * beside it, and `am instrument` runs it in the simulator that is already up.
 */
internal class VirtualDevice(
  val config: Config,
  /** The simulator JVM's command for [apk]: the system APK, or an installed one. */
  private val simulatorCommand: (apk: File) -> List<String>,
  /** Lines the simulator prints that are not this device's replies; a control client's. */
  private val onLine: (String) -> Unit,
  val log: (String) -> Unit,
  private val withRestoreDir: (List<String>, File) -> List<String> = ::injectRestoreDataProperty,
  /** An APK's classes as the simulator loads them, in a jar. */
  private val convertClasses: (apk: File) -> File = { it },
) {

  data class Config(
    val formFactor: ApkFormFactor,
    val sdk: Int,
    /** The console port; adb's is the next one, as an emulator's are. */
    val consolePort: Int,
    val avdName: String,
    /** The device's own storage: `/data/local/tmp`, `/sdcard`, installed APKs. */
    val dir: File,
    val systemApk: File,
    val widthPx: Int,
    val heightPx: Int,
    val densityDpi: Int,
    val fingerprint: String? = null,
    /** The `--device` preset name (e.g. `foldable`, `foldable-folded`, `tablet`, `desktop`). */
    val devicePreset: String? = null,
  ) {
    val adbPort: Int
      get() = consolePort + 1

    val serial: String
      get() = "emulator-$consolePort"

    val isFoldable: Boolean
      get() =
        devicePreset.equals("foldable", ignoreCase = true) ||
          devicePreset.equals("foldable-folded", ignoreCase = true)
  }

  /** An installed package. */
  data class Installed(val packageName: String, val apk: File)

  private val lock = ReentrantLock()
  @Volatile private var link: SimulatorLink? = null
  @Volatile
  var installed: Installed? = null
    private set

  /** Completes with the exit code when the device should end: its simulator died, or `kill`. */
  val exit = CompletableFuture<Int>()

  val storage = DeviceStorage(config.dir, ::mountedVolumes)
  val packages = PackageInstaller(this)
  val shell = DeviceShell(this)
  val logcat = LogcatHub()
  val instrumentation = InstrumentationHub()
  val processes = DeviceProcesses(this)

  /**
   * The APKs installed beside the app, by package ([ApkRole.INSTRUMENTATION] and
   * [ApkRole.COMPANION]).
   */
  val helpers = ConcurrentHashMap<String, HelperPackage>()
  val displayIds = DisplayIdMap()
  val phoneCalls = PhoneCalls(this)
  val environment = ConcurrentHashMap<String, String>()

  val bootTimeMs: Long = System.currentTimeMillis()

  /**
   * `am set-debug-app`'s package, and whether it waits for a debugger (`-w`) and keeps doing so
   * after one launch (`--persistent`).
   */
  data class DebugApp(val packageName: String, val wait: Boolean, val persistent: Boolean)

  @Volatile
  var debugApp: DebugApp? = null
    private set

  /** Bumped whenever the debuggable process changes: `track-jdwp` and `track-app` resend. */
  private val processGeneration = java.util.concurrent.atomic.AtomicInteger()

  val processesVersion: Int
    get() = processGeneration.get()

  /** The debuggable processes: the running simulator JVM, while it runs. */
  fun debuggablePids(): List<Long> =
    link?.takeIf { it.alive && it.jdwpPort != null }?.let { listOf(it.pid) } ?: emptyList()

  /** The JVM [pid] names, if it is the running simulator and debuggable. */
  fun debuggable(pid: Long): SimulatorLink? = link?.takeIf {
    it.alive && it.pid == pid && it.jdwpPort != null
  }

  /** What ddmlib's `HELO` reports for [simulator]: its pid and the installed package. */
  fun jdwpProcess(simulator: SimulatorLink): Jdwp.Process =
    Jdwp.Process(
      pid = simulator.pid.toInt(),
      packageName = installed?.packageName ?: SYSTEM_PACKAGE,
      abi = abi(),
    )

  /** Debuggers attached now: a `jdwp:` stream that has carried a JDWP command. */
  val debuggers = java.util.concurrent.atomic.AtomicInteger()

  fun setDebugApp(app: DebugApp?) {
    debugApp = app
  }

  /**
   * Whether `am start` of the installed app should wait for a debugger: `-D`, or `am set-debug-app
   * -w` naming it. A non-persistent `set-debug-app` is used up by the launch, as on a device.
   */
  fun takeDebugWait(debugFlag: Boolean): Boolean {
    val pkg = installed?.packageName ?: return false
    val app = debugApp
    val named = app != null && app.packageName == pkg && app.wait
    if (named && !app!!.persistent) debugApp = null
    return debugFlag || named
  }

  /**
   * Starts the installed app's process again, stopped before `main` until a debugger attaches and
   * resumes it, as a device starts a process `am set-debug-app -w` names. Returns at once: the
   * returned future completes when the app is up, after the debugger let it run.
   */
  fun restartForDebugger(): CompletableFuture<SimulatorLink> {
    val apk = installed?.apk ?: config.systemApk
    // The app's data outlives its process on a device: what the running simulator has is copied
    // (`snapshotData`) and restored into the new one before its Application is created.
    val saved = kotlin.io.path.createTempDirectory("debug-restart").toFile()
    val data = File(saved, "data")
    val kept =
      link
        ?.takeIf { it.alive }
        ?.let {
          runCatching { it.request("snapshotData", "to" to JsonPrimitive(data.absolutePath)) }
        }
        ?.isSuccess == true
    val command = simulatorCommand(apk).let { if (kept) withRestoreDir(it, data) else it }
    val started = lock.withLock { bootCommand(command, suspend = true) }
    if (started == null) {
      saved.deleteRecursively()
      return CompletableFuture.failedFuture(
        SimulatorLink.SimulatorError("the device has shut down"),
      )
    }
    started.onExit().thenRun { saved.deleteRecursively() }
    return started.ready.whenComplete { _, _ -> saved.deleteRecursively() }.thenApply { started }
  }

  /**
   * Boots the device: on [apk] already installed when there is one, as `android-simulator --adb
   * app.apk` asks, so it boots once rather than empty and then again for the install. An APK that
   * cannot be installed leaves the device empty, and why is returned; a simulator that cannot start
   * throws.
   */
  fun start(apk: File? = null): Throwable? {
    val staged = apk?.let { runCatching { stage(it) } }
    val installedApk = staged?.getOrNull()
    val command = simulatorCommand(installedApk?.apk ?: config.systemApk)
    lock.withLock {
      installed = installedApk
      bootCommand(command)
    }
    return staged?.exceptionOrNull()
  }

  /** An event line of the device's own, to the control client beside the simulator's. */
  fun event(line: String) = onLine(line)

  /** The running simulator, once it is up; waits out an install's restart. */
  fun simulator(timeoutMs: Long = 180_000): SimulatorLink {
    val deadline = System.currentTimeMillis() + timeoutMs
    while (true) {
      if (exit.isDone) throw SimulatorLink.SimulatorError("the device has shut down")
      val current = link
      if (current != null) {
        try {
          current.ready.get(maxOf(1, deadline - System.currentTimeMillis()), TimeUnit.MILLISECONDS)
          return current
        } catch (e: java.util.concurrent.ExecutionException) {
          // A simulator replaced while booting is not the device failing.
          if (link === current)
            throw SimulatorLink.SimulatorError(e.cause?.message ?: "boot failed")
        } catch (e: java.util.concurrent.TimeoutException) {
          throw SimulatorLink.SimulatorError("the simulator did not boot in ${timeoutMs}ms")
        }
      }
      if (System.currentTimeMillis() > deadline) {
        throw SimulatorLink.SimulatorError("the simulator did not boot in ${timeoutMs}ms")
      }
      Thread.sleep(100)
    }
  }

  val booted: Boolean
    get() = link?.ready?.isDone == true && link?.ready?.isCompletedExceptionally == false

  /**
   * The removable volumes the running simulator has mounted (`usb attach` with `storage`), each
   * host directory by its UUID: none while it boots, or when it has no USB.
   */
  private fun mountedVolumes(): Map<String, File> {
    val current = link?.takeIf { booted } ?: return emptyMap()
    val status =
      try {
        current.request(
          JsonObject(mapOf("cmd" to JsonPrimitive("usb"), "op" to JsonPrimitive("status"))),
          VOLUMES_TIMEOUT_MS,
        )
      } catch (_: SimulatorLink.SimulatorError) {
        return emptyMap()
      }
    return (status["volumes"] as? JsonArray)
      .orEmpty()
      .mapNotNull { entry ->
        val volume = entry as? JsonObject ?: return@mapNotNull null
        val uuid = (volume["uuid"] as? JsonPrimitive)?.content ?: return@mapNotNull null
        val dir = (volume["dir"] as? JsonPrimitive)?.content ?: return@mapNotNull null
        uuid to File(dir)
      }
      .toMap()
  }

  /**
   * Installs [apk] (copied into the device first): an app, restarting the simulator on it, or
   * beside the app that is running an instrumentation APK or a package with no screen of its own.
   */
  fun install(apk: File): Installed {
    val current = installed
    val signals = ApkRole.signalsOf(apk)
    if (signals != null && signals.packageName != current?.packageName) {
      when (ApkRole.of(signals)) {
        ApkRole.INSTRUMENTATION -> return installBeside(apk, signals)
        // With no app to be beside, it is the app until one comes ([installApp]).
        ApkRole.COMPANION -> if (current != null) return installBeside(apk, signals)
        ApkRole.INPUT_METHOD ->
          throw IllegalArgumentException(
            "${signals.packageName} is only an input method, and the simulator has its own keyboard",
          )
        ApkRole.APP -> Unit
      }
    }
    return installApp(apk)
  }

  /**
   * Makes [packageName], a package beside the app with no launcher activity, the app: `am start` of
   * one of its activities is how such an app is opened. False for any other package.
   */
  fun promote(packageName: String): Boolean {
    val companion = helpers[packageName] ?: return false
    if (ApkRole.of(companion.signals) != ApkRole.COMPANION) return false
    installApp(companion.apk)
    return true
  }

  /**
   * The package [packageName] an instrumentation may target: one beside the app, or one that would
   * be if there were an app to be beside.
   */
  fun companion(packageName: String): HelperPackage? =
    helpers[packageName] ?: installed?.takeIf { it.packageName == packageName }?.let(::asCompanion)

  private fun asCompanion(current: Installed): HelperPackage? {
    val signals =
      ApkRole.signalsOf(current.apk)?.takeIf { ApkRole.of(it) == ApkRole.COMPANION } ?: return null
    return HelperPackage(current.packageName, current.apk, convertClasses(current.apk), signals)
  }

  /** The classes in [file], a dex file or an archive of them pushed to the device, in a jar. */
  fun classesOf(file: File): File =
    convertClasses(DeviceProcesses.stage(file, File(config.dir, "data/dalvik-cache")))

  private fun installApp(apk: File): Installed {
    val staged = stage(apk)
    // Convert outside `lock` so a slow or failing dex2jar conversion neither blocks `stop()`
    // nor tears down the currently running simulator.
    val command = simulatorCommand(staged.apk)
    val replaced = installed?.takeIf { it.packageName != staged.packageName }
    val beside = replaced?.let(::asCompanion)
    lock.withLock {
      if (beside != null) helpers[beside.packageName] = beside
      else replaced?.let { log("replacing ${it.packageName}") }
      installed = staged
      helpers.remove(staged.packageName)
      bootCommand(command)
    }
    simulator()
    onLine("""{"event":"installed","package":"${staged.packageName}"}""")
    return staged
  }

  private fun installBeside(apk: File, signals: ManifestSignals): Installed {
    stopInstrumentation(signals.packageName)
    val staged = stage(apk)
    try {
      helpers[staged.packageName] =
        HelperPackage(staged.packageName, staged.apk, convertClasses(staged.apk), signals)
    } catch (e: Exception) {
      helpers.remove(staged.packageName)
      staged.apk.parentFile.deleteRecursively()
      throw e
    }
    onLine("""{"event":"installed","package":"${staged.packageName}","beside":true}""")
    return staged
  }

  /** `am force-stop` of a package beside the app: its runs end, and the app is left alone. */
  fun stopInstrumentation(packageName: String) {
    if (!helpers.containsKey(packageName)) return
    link
      ?.takeIf { it.alive && booted }
      ?.request(
        "instrument",
        "op" to JsonPrimitive("stop"),
        "package" to JsonPrimitive(packageName),
      )
  }

  /** Checks [apk]'s package and copies it to where an installed APK lives on the device. */
  private fun stage(apk: File): Installed {
    val packageName =
      ApkFormFactor.packageOf(apk) ?: throw IllegalArgumentException("not an APK: no manifest")
    if (packageName == SYSTEM_PACKAGE) throw IllegalArgumentException("cannot replace the system")
    // The manifest's package names a directory here, so it must be one, as the platform's
    // package parser requires before anything is written.
    if (!PACKAGE_NAME.matches(packageName)) {
      throw IllegalArgumentException("invalid package name in the manifest: $packageName")
    }
    val apps = File(config.dir, "data/app").canonicalFile
    val target = File(apps, "$packageName/base.apk")
    check(target.canonicalFile.parentFile.parentFile == apps) { "$packageName escapes data/app" }
    target.parentFile.mkdirs()
    if (apk.canonicalFile != target.canonicalFile) apk.copyTo(target, overwrite = true)
    return Installed(packageName, target)
  }

  /** Uninstalls [packageName], back to the system UI alone; false when it is not installed. */
  fun uninstall(packageName: String): Boolean {
    helpers[packageName]?.let { helper ->
      stopInstrumentation(packageName)
      helpers.remove(packageName)
      helper.apk.parentFile.deleteRecursively()
      onLine("""{"event":"uninstalled","package":"$packageName"}""")
      return true
    }
    if (installed?.packageName != packageName) return false
    val command = simulatorCommand(config.systemApk)
    lock.withLock {
      val current = installed ?: return false
      if (current.packageName != packageName) return false
      installed = null
      current.apk.parentFile.deleteRecursively()
      bootCommand(command)
    }
    simulator()
    onLine("""{"event":"uninstalled","package":"$packageName"}""")
    return true
  }

  /**
   * `adb reboot` or snapshot load: the simulator starts again on what is installed. Returns any
   * `startup.restoreError` reported in the `ready` event, or `null` on a clean boot/restore.
   */
  fun reboot(restoreFrom: File? = null): String? {
    while (true) {
      val snapshot = installed
      val baseCommand = simulatorCommand(snapshot?.apk ?: config.systemApk)
      val command =
        if (restoreFrom != null) withRestoreDir(baseCommand, restoreFrom) else baseCommand
      val booted = lock.withLock {
        if (installed != snapshot) return@withLock false
        bootCommand(command)
        true
      }
      if (booted) break
    }
    val link = simulator()
    val event = runCatching { link.readyEvent.getNow(null) }.getOrNull()
    val startup =
      (event?.get("startup") as? kotlinx.serialization.json.JsonObject)
        ?: ((event?.get("info") as? kotlinx.serialization.json.JsonObject)?.get("startup")
          as? kotlinx.serialization.json.JsonObject)
    return (startup?.get("restoreError") as? kotlinx.serialization.json.JsonPrimitive)
      ?.takeIf { it.isString }
      ?.content
      ?.takeIf { it.isNotBlank() }
  }

  /**
   * Replaces the running simulator with one booted from [command]. The old one is dropped from
   * [link] before it is stopped, so only the current simulator ending ends the device.
   */
  private fun bootCommand(command: List<String>, suspend: Boolean = false): SimulatorLink? {
    if (exit.isDone) return null
    val old = link
    link = null
    displayIds.clear()
    old?.stop()
    processGeneration.incrementAndGet()
    // Every process on the device is debuggable, as on a userdebug emulator image: a JDWP agent on
    // a loopback port of its own, reached through `jdwp:<pid>`.
    val jdwpPort = Jdwp.freePort()
    val started =
      SimulatorLink(
        Jdwp.withAgent(command, Jdwp.agent(jdwpPort, suspend)),
        jdwpPort = jdwpPort,
        waitsForDebugger = suspend,
      ) { line ->
        if (!logcat.offer(line) && !instrumentation.offer(line) && !processes.offer(line))
          onLine(line)
      }
    link = started
    processGeneration.incrementAndGet()
    // A follower outlives the simulator an install replaces: the new one follows for it too.
    // Run asynchronously: `ready` is completed on SimulatorLink's stdout-reader thread, so a
    // synchronous `request()` here would deadlock waiting for a reply from the same thread.
    if (logcat.active) started.ready.thenRunAsync { followLog(started) }
    if (phoneCalls.hasStateToSync()) {
      started.ready.thenRunAsync { phoneCalls.syncTo(started) }
    }
    started.onExit().thenAccept { process ->
      processGeneration.incrementAndGet()
      if (link === started) exit.complete(process.exitValue())
    }
    return started
  }

  /**
   * Follows the log for an `adb logcat`, handing each new entry to [listener] until the returned
   * subscription is closed.
   */
  fun followLog(listener: (LogcatEntry) -> Unit): AutoCloseable =
    logcat.subscribe(
      listener,
      arm = { followLog(simulator()) },
      disarm = {
        link
          ?.takeIf { it.alive }
          ?.let { simulator -> runCatching { simulator.request(LogcatHub.STOP) } }
      },
    )

  private fun followLog(simulator: SimulatorLink) {
    runCatching { simulator.request(LogcatHub.FOLLOW) }
      .onFailure { log("logcat: could not follow (${it.message})") }
  }

  fun stop() {
    lock.withLock {
      val old = link
      link = null
      old?.stop()
    }
    exit.complete(0)
  }

  /** `getprop`: what an emulator's system image reports, for this device. */
  fun properties(): Map<String, String> {
    val formFactor = config.formFactor
    val abi = abi()
    val model =
      when {
        formFactor == ApkFormFactor.WEAR -> "Compose Preview Watch"
        formFactor == ApkFormFactor.TV -> "Compose Preview TV"
        formFactor == ApkFormFactor.GLIMMER -> "Compose Preview AI Glasses"
        formFactor == ApkFormFactor.XR -> "Compose Preview XR"
        formFactor == ApkFormFactor.QUEST -> "Compose Preview Quest"
        formFactor == ApkFormFactor.CAR -> "Compose Preview Car"
        config.isFoldable -> "Compose Preview Foldable"
        else -> "Compose Preview Simulator"
      }
    val characteristics =
      when (formFactor) {
        ApkFormFactor.WEAR -> "nosdcard,watch"
        ApkFormFactor.TV -> "tv,emulator"
        ApkFormFactor.CAR -> "automotive,emulator"
        else -> "emulator"
      }
    val productName =
      when (formFactor) {
        ApkFormFactor.WEAR -> "simulator_wear"
        ApkFormFactor.TV -> "simulator_tv"
        ApkFormFactor.GLIMMER -> "simulator_glasses"
        ApkFormFactor.XR -> "simulator_xr"
        ApkFormFactor.QUEST -> "simulator_quest"
        ApkFormFactor.CAR -> "simulator_car"
        else -> "simulator_phone"
      }
    return linkedMapOf(
      "dev.bootcomplete" to (if (booted) "1" else "0"),
      "init.svc.bootanim" to (if (booted) "stopped" else "running"),
      "persist.sys.locale" to "en-US",
      "persist.sys.timezone" to java.util.TimeZone.getDefault().id,
      "ro.adb.secure" to "0",
      "ro.boot.qemu" to "1",
      "ro.boot.qemu.avd_name" to config.avdName,
      "ro.build.characteristics" to characteristics,
      "ro.build.fingerprint" to
        (config.fingerprint
          ?: "composeai/simulator/simulator:${release()}/SIM/1:userdebug/dev-keys"),
      "ro.build.id" to "SIM",
      "ro.build.tags" to "dev-keys",
      "ro.build.type" to "userdebug",
      "ro.build.version.codename" to "REL",
      "ro.build.version.release" to release(),
      "ro.build.version.sdk" to config.sdk.toString(),
      "ro.debuggable" to "1",
      "ro.kernel.qemu" to "1",
      "ro.kernel.qemu.avd_name" to config.avdName,
      "ro.product.brand" to "composeai",
      "ro.product.cpu.abi" to abi,
      "ro.product.cpu.abilist" to
        "$abi,arm64-v8a,x86_64,x86,armeabi-v7a,armeabi".split(',').distinct().joinToString(","),
      "ro.product.device" to "simulator",
      "ro.product.locale" to "en-US",
      "ro.product.manufacturer" to "Compose Preview",
      "ro.product.model" to model,
      "ro.product.name" to productName,
      "ro.secure" to "1",
      "ro.serialno" to config.serial,
      "ro.sf.lcd_density" to config.densityDpi.toString(),
      "service.bootanim.exit" to (if (booted) "1" else "0"),
      "sys.boot_completed" to (if (booted) "1" else "0"),
    )
  }

  /** The `CNXN` banner: identity, then the features this device's services implement. */
  fun banner(): String {
    val p = properties()
    return "device::ro.product.name=${p["ro.product.name"]};" +
      "ro.product.model=${p["ro.product.model"]};ro.product.device=${p["ro.product.device"]};" +
      "features=${FEATURES.joinToString(",")}"
  }

  private fun release(): String = RELEASES[config.sdk] ?: config.sdk.toString()

  /** The device's ABI, as `ro.product.cpu.abi` reports it. */
  fun abi(): String =
    if (System.getProperty("os.arch").contains("aarch64")) "arm64-v8a" else "x86_64"

  companion object {
    /** The generated package the device boots with nothing installed ([SystemApk]). */
    const val SYSTEM_PACKAGE = SystemApk.PACKAGE

    /** How long a path under `/storage` waits for the simulator to list its mounted volumes. */
    private const val VOLUMES_TIMEOUT_MS = 5_000L

    /**
     * What `adb` may use: the v2 shell (exit codes, separate stderr), `exec:cmd` and `abb_exec:`
     * for streamed installs, and `push` creating directories. Not `stat_v2`/`ls_v2`, so the sync
     * protocol stays at `STAT`/`LIST`.
     */
    /** A Java package name of two or more segments, as `PackageParser` validates one. */
    val PACKAGE_NAME = Regex("""[A-Za-z][A-Za-z0-9_]*(\.[A-Za-z][A-Za-z0-9_]*)+""")

    val FEATURES = listOf("shell_v2", "cmd", "abb_exec", "fixed_push_mkdir")

    private val RELEASES =
      mapOf(
        30 to "11",
        31 to "12",
        32 to "12",
        33 to "13",
        34 to "14",
        35 to "15",
        36 to "16",
        37 to "17",
      )

    internal fun injectRestoreDataProperty(command: List<String>, restoreFrom: File): List<String> {
      if (command.isEmpty()) return command
      val exeName = File(command.first()).name
      if (!exeName.startsWith("java", ignoreCase = true)) return command
      val prefix = "-D${SimulatorSupervisor.RESTORE_PROPERTY}="
      val filtered = command.drop(1).filterNot { it.startsWith(prefix) }
      return buildList(filtered.size + 2) {
        add(command.first())
        add("$prefix${restoreFrom.absolutePath}")
        addAll(filtered)
      }
    }
  }

  /**
   * Bidirectional map between client-visible secondary display IDs (requested via gRPC
   * `setDisplayConfigurations` or console `multidisplay add`) and the simulator's
   * framework-allocated display IDs (`Displays.add`), which Robolectric assigns monotonically.
   */
  class DisplayIdMap {
    private val clientToSim = LinkedHashMap<Int, Int>()
    private val simToClient = LinkedHashMap<Int, Int>()

    @Synchronized fun hasClientId(clientId: Int): Boolean = clientId == 0 || clientId in clientToSim

    @Synchronized
    fun toSimulatorId(clientId: Int): Int {
      if (clientId == 0) return 0
      return clientToSim[clientId] ?: clientId
    }

    @Synchronized
    fun toClientId(simId: Int): Int {
      if (simId == 0) return 0
      simToClient[simId]?.let {
        return it
      }
      if (simId !in clientToSim) {
        bind(simId, simId)
        return simId
      }
      var candidate = 1
      while (candidate in clientToSim) candidate++
      bind(candidate, simId)
      return candidate
    }

    @Synchronized
    fun bind(clientId: Int, simId: Int) {
      if (clientId == 0 || simId == 0) return
      clientToSim.remove(clientId)?.let { oldSim -> simToClient.remove(oldSim) }
      simToClient.remove(simId)?.let { oldClient -> clientToSim.remove(oldClient) }
      clientToSim[clientId] = simId
      simToClient[simId] = clientId
    }

    @Synchronized
    fun unbindClient(clientId: Int): Int? {
      val simId = clientToSim.remove(clientId) ?: return null
      simToClient.remove(simId)
      return simId
    }

    /**
     * Reconciles mappings against the live simulator displays: drops removed displays, reserves
     * identity IDs for unmapped displays whose ID is free, then allocates free fallback IDs for any
     * remaining unmapped displays whose simulator ID collides with an existing client ID.
     */
    @Synchronized
    fun reconcile(liveSimIds: Collection<Int>) {
      val liveSet = liveSimIds.toSet()
      val stale = simToClient.keys.filter { it !in liveSet }
      for (simId in stale) {
        val clientId = simToClient.remove(simId)
        if (clientId != null) clientToSim.remove(clientId)
      }
      val unmapped = liveSimIds.filter { it != 0 && it !in simToClient }
      val colliding = mutableListOf<Int>()
      for (simId in unmapped) {
        if (simId !in clientToSim) {
          bind(simId, simId)
        } else {
          colliding += simId
        }
      }
      for (simId in colliding) {
        var candidate = 1
        while (candidate in clientToSim) candidate++
        bind(candidate, simId)
      }
    }

    @Synchronized
    fun clear() {
      clientToSim.clear()
      simToClient.clear()
    }
  }
}
