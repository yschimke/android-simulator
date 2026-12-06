package ee.schimke.composeai.simulator.service

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Fills in the index's missing startup screens ([SimulatorStartupShots]) without waiting for a
 * visitor: an app nobody has opened since its release (or since the state directory was new) would
 * otherwise show a letter placeholder for ever.
 *
 * A pass walks the registered apps and, for each one with a display whose shot is missing, of an
 * older version, or stale ([SimulatorStartupShots.wants]), starts a session of its own on that
 * display, waits for it to settle past [SimulatorSessions.STARTUP_SETTLE_MILLIS], takes one frame
 * per device (which [SimulatorSessions.onStartupFrame] hands to the shots as a visitor's would),
 * and ends it. Every display a device offers ([SimulatorDeviceProfile.forDevice]) gets its own
 * shot, so the viewer shows a tablet's startup screen in a tablet's frame: an app takes one session
 * per display, each device of a paired session on its next missing one.
 *
 * It only ever runs on an otherwise idle host, one session at a time: a pass waits until no other
 * session is open, and gives its session up as soon as a visitor's is waiting for room. A display
 * whose session fails is left alone for [retryFailedMillis], so a broken release (or a display it
 * cannot run) is not booted every pass. A pass runs shortly after start-up, when [request]ed (a new
 * release lands), and every [intervalMillis].
 */
class SimulatorStartupShotFiller(
  private val sessions: SimulatorSessions,
  private val registry: SimulatorAppRegistry,
  private val shots: SimulatorStartupShots,
  private val intervalMillis: Long = TimeUnit.MINUTES.toMillis(30),
  private val initialDelayMillis: Long = TimeUnit.MINUTES.toMillis(2),
  private val retryFailedMillis: Long = TimeUnit.HOURS.toMillis(6),
  /** How long one app may take from queued to its shots: a first conversion is minutes. */
  private val perAppTimeoutMillis: Long = TimeUnit.MINUTES.toMillis(12),
  private val pollMillis: Long = 250,
  private val clock: () -> Long = System::currentTimeMillis,
  private val sleep: (Long) -> Unit = Thread::sleep,
  private val onLog: (String) -> Unit = System.err::println,
) : AutoCloseable {
  private val executor: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "simulator-startup-shot-filler").apply {
      isDaemon = true
      priority = Thread.MIN_PRIORITY
    }
  }
  private val pending = AtomicBoolean(false)
  /**
   * When each `appId@version` (its default displays failed: the app is broken) or
   * `appId@version/profile` (that display alone failed) last failed to give a shot.
   */
  private val failedAt = ConcurrentHashMap<String, Long>()

  fun start(): SimulatorStartupShotFiller {
    executor.scheduleWithFixedDelay(
      ::request,
      initialDelayMillis,
      intervalMillis,
      TimeUnit.MILLISECONDS,
    )
    return this
  }

  /** Run a pass soon. Requests made before it starts are one pass. */
  fun request() {
    if (!pending.compareAndSet(false, true)) return
    runCatching {
      executor.execute {
        pending.set(false)
        runCatching { pass() }.onFailure { onLog("serve: simulator startup shots: $it") }
      }
    }
      .onFailure { pending.set(false) }
  }

  /**
   * The next session one app needs: the mode to start, and the display each of its devices starts
   * on ([profiles], by device; a device absent here starts on its default).
   */
  internal data class Wanted(
    val appId: String,
    val version: String?,
    val mode: SimulatorMode,
    val profiles: Map<SimulatorDevice, String> = emptyMap(),
  ) {
    /** As [SimulatorSessions.start] takes them: only the displays that are not the default. */
    fun setups(): Map<SimulatorDevice, SimulatorDeviceSetup> =
      profiles
        .filter { (device, id) -> id != SimulatorDeviceProfile.default(device).id }
        .mapValues { (_, id) -> SimulatorDeviceSetup(profile = id) }
  }

  /**
   * The next session each app missing a shot needs, in registry order: the one mode that covers
   * most of its missing displays' devices, each device on its first missing display.
   */
  internal fun wanted(): List<Wanted> =
    registry.list().mapNotNull { app ->
      val modes = app.modes.mapNotNull(SimulatorMode::of)
      if (modes.isEmpty()) return@mapNotNull null
      // The version a session of its current APKs reports, as SimulatorSessions.start names it.
      val version = app.apks.firstNotNullOfOrNull { it.version }
      if (backingOff(failureKey(app.appId, version, null))) return@mapNotNull null
      val missing =
        modes
          .flatMap { it.devices }
          .distinct()
          .flatMap { SimulatorDeviceProfile.forDevice(it) }
          .filter { shots.wants(app.appId, version, it.device, it) }
          .filterNot { backingOff(failureKey(app.appId, version, it.id)) }
      if (missing.isEmpty()) return@mapNotNull null
      val devices = missing.map { it.device }.toSet()
      // The smallest mode with every missing device, else the one with most of them.
      val mode =
        modes.filter { it.devices.containsAll(devices) }.minByOrNull { it.devices.size }
          ?: modes.maxBy { m -> m.devices.count { it in devices } }
      val profiles =
        mode.devices
          .mapNotNull { d -> missing.firstOrNull { it.device == d }?.let { d to it.id } }
          .toMap()
      Wanted(app.appId, version, mode, profiles)
    }

  /**
   * One pass: a shot session at a time for the next one [wanted] names, while the host stays idle.
   * Returns how many sessions gave their shots.
   */
  internal fun pass(): Int {
    var filled = 0
    // Each session once a pass: one whose shots did not land waits for the next pass, and so does
    // the rest of an app one of whose sessions failed.
    val tried = mutableSetOf<Wanted>()
    val failedApps = mutableSetOf<String>()
    while (true) {
      if (executor.isShutdown) break
      val want = wanted().firstOrNull { it !in tried && it.appId !in failedApps } ?: break
      tried += want
      failedApps += want.appId
      if (sessions.runtime.availability() !is SimulatorRuntime.Availability.Ready) break
      if (!idle()) {
        onLog("serve: simulator startup shots: host busy, the rest wait for the next pass")
        break
      }
      if (shoot(want)) {
        filled++
        failedApps -= want.appId
      }
    }
    return filled
  }

  /** No session but this filler's own is open. */
  private fun idle(): Boolean = sessions.all().none { !it.stage.ended }

  private fun shoot(want: Wanted): Boolean {
    val began = clock()
    val started =
      sessions.start(
        want.appId,
        want.mode,
        SimulatorSessions.Kind.PAGE,
        SimulatorControlPolicy.Tier.VIEWER,
        ownerKey = OWNER,
        setups = want.setups(),
      )
    val session =
      when (started) {
        is SimulatorSessions.Started.Ok -> started.session
        else -> {
          onLog("serve: simulator startup shots: ${want.appId}: not started: $started")
          failed(want)
          return false
        }
      }
    var why = "done"
    try {
      while (true) {
        if (executor.isShutdown) return false.also { why = "shutting down" }
        // A visitor waiting for room goes first: this session is only ever spare capacity.
        if (sessions.all().any { it !== session && it.stage == SimulatorStage.QUEUED }) {
          why = "gave way to a visitor's session"
          return false
        }
        val stage = session.stage
        if (stage.ended) {
          why = "ended ${stage.id}: ${session.failureReason ?: "no reason"}"
          failed(want)
          onLog("serve: simulator startup shots: ${want.appId} ${want.label()}: $why")
          return false
        }
        if (clock() - began > perAppTimeoutMillis) {
          why = "no shot in ${perAppTimeoutMillis / 1000}s"
          failed(want)
          onLog("serve: simulator startup shots: ${want.appId} ${want.label()}: $why")
          return false
        }
        // Keep it from being swept as abandoned or paused as hidden while it settles.
        sessions.touch(session)
        val liveAt = session.firstLiveAtMillis
        if (
          stage == SimulatorStage.LIVE &&
            liveAt != null &&
            clock() - liveAt >= SimulatorSessions.STARTUP_SETTLE_MILLIS + SETTLE_MARGIN_MILLIS
        ) {
          // A screenshot that throws or times out fails this app alone: the pass goes on.
          val taken =
            try {
              session.devices.mapNotNull { sessions.frame(session, it, format = "png") }
            } catch (e: Exception) {
              why = "screenshot failed: ${e.message ?: e}"
              failed(want)
              onLog("serve: simulator startup shots: ${want.appId} ${want.label()}: $why")
              return false
            }
          if (taken.size == session.devices.size) {
            onLog(
              "serve: simulator startup shots: ${want.appId} ${want.label()} taken in " +
                "${(clock() - began) / 1000}s",
            )
            return true
          }
        }
        sleep(pollMillis)
      }
    } finally {
      sessions.close(session.id, "startup shot $why")
    }
  }

  /**
   * Leave [want]'s displays alone for [retryFailedMillis]; the whole app, when one of them was a
   * device's default display: an app that cannot start there is broken, not just its other sizes.
   */
  private fun failed(want: Wanted) {
    val at = clock()
    val ids = want.profiles.values
    if (
      ids.isEmpty() ||
        ids.any { id ->
          SimulatorDeviceProfile.ALL.any {
            it.id == id && it == SimulatorDeviceProfile.default(it.device)
          }
        }
    ) {
      failedAt[failureKey(want.appId, want.version, null)] = at
    } else {
      ids.forEach { failedAt[failureKey(want.appId, want.version, it)] = at }
    }
  }

  private fun backingOff(key: String): Boolean {
    val failed = failedAt[key] ?: return false
    return clock() - failed < retryFailedMillis
  }

  private fun failureKey(appId: String, version: String?, profile: String?) =
    if (profile == null) "$appId@$version" else "$appId@$version/$profile"

  override fun close() {
    executor.shutdownNow()
  }

  private fun Wanted.label(): String =
    if (profiles.isEmpty()) mode.id else "${mode.id} (${profiles.values.joinToString()})"

  companion object {
    /** The owner its sessions are started under: one at a time, never a person's. */
    const val OWNER = "system:startup-shots"
    /** Past the settle time, so the frame is surely a startup frame and not the splash. */
    internal const val SETTLE_MARGIN_MILLIS = 2_000L
  }
}
