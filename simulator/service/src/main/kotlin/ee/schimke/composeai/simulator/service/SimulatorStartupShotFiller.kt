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
 * A pass walks the registered apps and, for each one with a device whose shot is missing, of an
 * older version, or stale ([SimulatorStartupShots.wants]), starts a session of its own, waits for
 * it to settle past [SimulatorSessions.STARTUP_SETTLE_MILLIS], takes one frame per device (which
 * [SimulatorSessions.onStartupFrame] hands to the shots as a visitor's would), and ends it.
 *
 * It only ever runs on an otherwise idle host, one session at a time: a pass waits until no other
 * session is open, and gives its session up as soon as a visitor's is waiting for room. An app
 * whose session fails is left alone for [retryFailedMillis], so a broken release is not booted
 * every pass. A pass runs shortly after start-up, when [request]ed (a new release lands), and every
 * [intervalMillis].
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
  /** When each `appId@version` last failed to give a shot. */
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

  /** What one app still needs: the mode to start, and the devices it should give shots of. */
  internal data class Wanted(val appId: String, val version: String?, val mode: SimulatorMode)

  /** The apps missing a shot, in registry order, with the one mode that covers most of them. */
  internal fun wanted(): List<Wanted> =
    registry.list().mapNotNull { app ->
      val modes = app.modes.mapNotNull(SimulatorMode::of)
      if (modes.isEmpty()) return@mapNotNull null
      // The version a session of its current APKs reports, as SimulatorSessions.start names it.
      val version = app.apks.firstNotNullOfOrNull { it.version }
      val devices = modes.flatMap { it.devices }.distinct()
      val missing = devices.filter { shots.wants(app.appId, version, it) }.toSet()
      if (missing.isEmpty()) return@mapNotNull null
      val failed = failedAt["${app.appId}@$version"]
      if (failed != null && clock() - failed < retryFailedMillis) return@mapNotNull null
      // The smallest mode with every missing device, else the one with most of them.
      val mode =
        modes.filter { it.devices.containsAll(missing) }.minByOrNull { it.devices.size }
          ?: modes.maxBy { m -> m.devices.count { it in missing } }
      Wanted(app.appId, version, mode)
    }

  /** One pass: a shot session per app in [wanted], while the host stays idle. Returns how many. */
  internal fun pass(): Int {
    var filled = 0
    for (want in wanted()) {
      if (executor.isShutdown) break
      if (sessions.runtime.availability() !is SimulatorRuntime.Availability.Ready) break
      if (!idle()) {
        onLog("serve: simulator startup shots: host busy, the rest wait for the next pass")
        break
      }
      if (shoot(want)) filled++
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
      )
    val session =
      when (started) {
        is SimulatorSessions.Started.Ok -> started.session
        else -> {
          onLog("serve: simulator startup shots: ${want.appId}: not started: $started")
          failedAt["${want.appId}@${want.version}"] = clock()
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
          failedAt["${want.appId}@${want.version}"] = clock()
          onLog("serve: simulator startup shots: ${want.appId} ${want.mode.id}: $why")
          return false
        }
        if (clock() - began > perAppTimeoutMillis) {
          why = "no shot in ${perAppTimeoutMillis / 1000}s"
          failedAt["${want.appId}@${want.version}"] = clock()
          onLog("serve: simulator startup shots: ${want.appId} ${want.mode.id}: $why")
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
              failedAt["${want.appId}@${want.version}"] = clock()
              onLog("serve: simulator startup shots: ${want.appId} ${want.mode.id}: $why")
              return false
            }
          if (taken.size == session.devices.size) {
            onLog(
              "serve: simulator startup shots: ${want.appId} ${want.mode.id} taken in " +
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

  override fun close() {
    executor.shutdownNow()
  }

  companion object {
    /** The owner its sessions are started under: one at a time, never a person's. */
    const val OWNER = "system:startup-shots"
    /** Past the settle time, so the frame is surely a startup frame and not the splash. */
    internal const val SETTLE_MARGIN_MILLIS = 2_000L
  }
}
