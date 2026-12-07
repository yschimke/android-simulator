package ee.schimke.composeai.simulator.service

import java.io.File
import kotlin.math.exp
import kotlin.math.roundToLong
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

private val LAUNCH_JSON = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
  explicitNulls = false
}

/**
 * Where a launch is, finer than its [SimulatorStage]: the stage says what the pool is doing with
 * it, the phase what the simulator is doing while it boots. Each child phase starts at one of the
 * simulator's own `startup` marks (`Startup.java`), so they follow its JVM as it goes.
 *
 * [defaultMillis] is what a phase is expected to take before any launch of the app has been timed:
 * measured on a small sample app (`samples/sysui`) on a cold runner: 0.2 s to `main`, 11.4 s
 * loading Android, 4.7 s starting the app, 3.0 s to its first frame.
 */
enum class SimulatorBootPhase(val id: String, val label: String, val defaultMillis: Long) {
  /** Waiting in the pool's queue: how long depends on others, so it is not in the progress. */
  QUEUED("queued", "Waiting for a free simulator", 0),
  /** Admitted: the runtime finds and checks the app's converted build. */
  STARTING("starting", "Starting the simulator", 500),
  /** A first launch of this build: its dex converted to JVM bytecode. */
  CONVERTING("converting", "Converting the app (first launch of this build)", 30_000),
  /** The simulator's JVM starting, up to its `main`. */
  JVM("jvm", "Starting the simulator's JVM", 1_500),
  /** Robolectric's sandbox: the Android framework loaded and instrumented. */
  SANDBOX("sandbox", "Loading Android", 10_000),
  /** The app's providers and `Application.onCreate()`. */
  APPLICATION("application", "Starting the app", 4_000),
  /** The first activity, to its first frame. */
  FIRST_ACTIVITY("firstActivity", "Drawing the first screen", 3_000),
  /** The service's own set-up once it is up: test data, restored screens, a start link. */
  SETUP("setup", "Setting up the device", 500),
  LIVE("live", "Live", 0);

  companion object {
    /**
     * The phase a simulator's `startup` event starts: `launched` (the runtime started its JVM) and
     * the marks `Startup` makes. `providers` falls within the app's own start.
     */
    fun ofStartupMark(mark: String?): SimulatorBootPhase? =
      when (mark) {
        "launched" -> JVM
        "main" -> SANDBOX
        "sandbox" -> APPLICATION
        "application" -> FIRST_ACTIVITY
        else -> null
      }

    /** The phases a launch's progress counts: those after the queue, before it is live. */
    val COUNTED = listOf(STARTING, CONVERTING, JVM, SANDBOX, APPLICATION, FIRST_ACTIVITY, SETUP)
  }
}

/**
 * One launch's phases as they happen: from the request (or a wake) to live, or to how it ended.
 * Phases only move forward. With several devices booting at once a phase is reached when the last
 * of them reaches it: the session is as far along as its slowest device.
 */
class SimulatorLaunchTimeline(startedAtMillis: Long, val wake: Boolean = false) {
  /** When the launch was asked for: a session's creation, or the input that woke it. */
  var startedAtMillis: Long = startedAtMillis
    private set

  private val entered = linkedMapOf(SimulatorBootPhase.QUEUED to startedAtMillis)
  private val reached = HashMap<SimulatorDevice, SimulatorBootPhase>()
  private val childStartup = LinkedHashMap<String, JsonObject>()

  /** What each counted phase is expected to take: the app's history, else the defaults. */
  @Volatile var expected: Map<SimulatorBootPhase, Long> = defaults()

  /** How it ended (`live`, `failed`, `closed`); null while it is still starting. */
  @Volatile
  var outcome: String? = null
    private set

  @Synchronized fun phase(): SimulatorBootPhase = entered.keys.last()

  @Synchronized fun enteredAt(phase: SimulatorBootPhase): Long? = entered[phase]

  /** Move on to [phase] at [now], unless the launch is already there or past it. */
  @Synchronized
  fun enter(phase: SimulatorBootPhase, now: Long) {
    if (outcome != null || phase.ordinal <= phase().ordinal) return
    entered[phase] = now
  }

  /**
   * [device] reached [phase]; the launch enters it once every one of [booting] has. Devices not
   * heard from yet count as not there.
   */
  @Synchronized
  fun reach(
    device: SimulatorDevice,
    phase: SimulatorBootPhase,
    booting: Collection<SimulatorDevice>,
    now: Long,
  ) {
    val was = reached[device]
    if (was == null || phase.ordinal > was.ordinal) reached[device] = phase
    val slowest = booting.minOfOrNull { reached[it]?.ordinal ?: -1 }?.takeIf { it >= 0 } ?: return
    enter(SimulatorBootPhase.entries[slowest], now)
  }

  /** The simulator's own account of its start, from its `ready` event. */
  @Synchronized
  fun childStartup(device: SimulatorDevice, startup: JsonObject) {
    childStartup[device.id] = startup
  }

  /** It ended: [outcome] at [now]. Only the first end counts. */
  @Synchronized
  fun finish(outcome: String, now: Long): Boolean {
    if (this.outcome != null) return false
    if (outcome == "live") entered[SimulatorBootPhase.LIVE] = now
    this.outcome = outcome
    endedAtMillis = now
    return true
  }

  @Volatile
  var endedAtMillis: Long? = null
    private set

  /** Each phase it went through: when it started (from [startedAtMillis]) and for how long. */
  @Synchronized
  fun phases(now: Long): List<SimulatorLaunchPhaseV1> {
    val list = entered.entries.toList()
    return list.mapIndexed { i, (phase, at) ->
      val end = list.getOrNull(i + 1)?.value ?: endedAtMillis ?: now
      SimulatorLaunchPhaseV1(
        phase.id,
        startMillis = at - startedAtMillis,
        durationMillis = if (phase == SimulatorBootPhase.LIVE) null else end - at,
      )
    }
  }

  /** How long each phase it finished took. */
  @Synchronized
  fun durations(): Map<SimulatorBootPhase, Long> {
    val list = entered.entries.toList()
    return list.zipWithNext().associate { (a, b) -> a.key to b.value - a.value }
  }

  @Synchronized fun childStartup(): Map<String, JsonObject> = LinkedHashMap(childStartup)

  /**
   * How far along it is, 0 to 1, from what each counted phase is expected to take: the phases done
   * count in full, the current one by how long it has run. A phase running over its time slows
   * towards its end rather than passing it, so the bar never runs backwards or claims more than is
   * done; nor does a phase the launch turns out to need (a conversion) take back what was shown.
   * Null while queued: that wait is others' boots, not this one's.
   */
  @Synchronized
  fun progress(now: Long): Progress? {
    val current = phase()
    if (current == SimulatorBootPhase.QUEUED || outcome != null) return null
    // Conversion counts only when this launch converts: most find the build already converted.
    val counted =
      SimulatorBootPhase.COUNTED.filter {
        it != SimulatorBootPhase.CONVERTING || SimulatorBootPhase.CONVERTING in entered
      }
    val weight = counted.associateWith { (expected[it] ?: it.defaultMillis).coerceAtLeast(1) }
    val total = weight.values.sum().toDouble()
    var done = 0.0
    var remaining = 0.0
    for (phase in counted) {
      val w = weight.getValue(phase).toDouble()
      when {
        phase.ordinal < current.ordinal -> done += w
        phase == current -> {
          val ran = (now - (entered[phase] ?: now)).coerceAtLeast(0).toDouble()
          val share = easedShare(ran / w)
          done += w * share
          remaining += (w - ran).coerceAtLeast(w * (1 - share))
        }
        else -> remaining += w
      }
    }
    // Never less than it said before: a conversion joining the launch adds its time to the whole,
    // which would otherwise pull the share already shown back. The bar waits for the work instead.
    val fraction = maxOf(reported, (done / total).coerceIn(0.0, 1.0))
    reported = fraction
    return Progress(fraction, remaining.roundToLong())
  }

  /** The most [progress] has reported: what it never goes back below. */
  private var reported = 0.0

  data class Progress(val fraction: Double, val remainingMillis: Long)

  companion object {
    fun defaults(): Map<SimulatorBootPhase, Long> =
      SimulatorBootPhase.COUNTED.associateWith { it.defaultMillis }

    /**
     * The share of a phase shown done once it has run [r] times its expected length: in step up to
     * 0.8, then easing towards (never reaching) 1, with no kink where the two meet.
     */
    internal fun easedShare(r: Double): Double =
      if (r <= 0.8) r.coerceAtLeast(0.0) else 1 - 0.2 * exp(-(r - 0.8) / 0.2)
  }
}

@Serializable
data class SimulatorLaunchPhaseV1(
  val phase: String,
  /** From the launch's start (its request, or the input that woke it). */
  val startMillis: Long,
  /** Null for `live`, and for the phase it is in while it runs: so far. */
  val durationMillis: Long?,
)

/** One launch, from its request to live or to how it ended: what the launch log keeps. */
@Serializable
data class SimulatorLaunchRecordV1(
  val schema: String = "compose-preview/simulator-launch/v1",
  val sessionId: String,
  val appId: String,
  val mode: String,
  val version: String? = null,
  val devices: List<String>,
  /** A wake from hibernation, restoring the app where it was, rather than a fresh start. */
  val wake: Boolean = false,
  val guest: Boolean = false,
  /** `live`, `failed` (with [code]) or `closed` before it was live. */
  val outcome: String,
  val code: String? = null,
  val startedAtEpochMillis: Long,
  val totalMillis: Long,
  /** The phase it was in when it ended: where a failed or abandoned launch stopped. */
  val lastPhase: String,
  val phases: List<SimulatorLaunchPhaseV1>,
  /** Each device's own account of its start (`jvmMs`, `sandboxMs`, ...), from its `ready`. */
  val childStartup: Map<String, JsonObject> = emptyMap(),
)

@Serializable
data class SimulatorLaunchesV1(
  val schema: String = "compose-preview/simulator-launches/v1",
  /** Newest first. */
  val launches: List<SimulatorLaunchRecordV1>,
  /** What each app's phases are expected to take now, by `appId/mode` (`/wake` for wakes), ms. */
  val expectedMillis: Map<String, Map<String, Long>>,
)

/**
 * Every launch's timing: kept for analysis after the fact, and learned from, so a launch's progress
 * follows how long its own app takes. Each finished launch is appended to [log] (JSON lines, one
 * [SimulatorLaunchRecordV1] each), which is read back on start, and the newest [keep] are held for
 * `/admin/simulator/launches`.
 */
class SimulatorLaunchTimings(
  private val log: File? = null,
  private val keep: Int = 200,
  /** The log is moved aside to `<name>.1` (replacing the last) past this size. */
  private val maxLogBytes: Long = 16L shl 20,
  private val onLog: (String) -> Unit = { System.err.println(it) },
) {
  private val recent = ArrayDeque<SimulatorLaunchRecordV1>()
  private val learned = HashMap<String, HashMap<SimulatorBootPhase, Double>>()

  init {
    log
      ?.takeIf { it.isFile }
      ?.let { file ->
        runCatching {
          file.useLines { lines ->
            lines.forEach { line ->
              runCatching {
                LAUNCH_JSON.decodeFromString(SimulatorLaunchRecordV1.serializer(), line)
              }
                .getOrNull()
                ?.let { remember(it) }
            }
          }
        }
          .onFailure { onLog("serve: launch log ${file.name} unreadable: $it") }
      }
  }

  /** What [appId]'s phases are expected to take in [mode]: its history, else the defaults. */
  @Synchronized
  fun expected(appId: String, mode: SimulatorMode, wake: Boolean): Map<SimulatorBootPhase, Long> {
    val history = learned[key(appId, mode.id, wake)] ?: learned[key(appId, mode.id, false)]
    return SimulatorBootPhase.COUNTED.associateWith { p ->
      history?.get(p)?.roundToLong() ?: p.defaultMillis
    }
  }

  /** A launch ended: log it, and learn from it if it went live. */
  fun record(record: SimulatorLaunchRecordV1) {
    synchronized(this) { remember(record) }
    log?.let { file ->
      runCatching {
        synchronized(this) {
          file.parentFile?.mkdirs()
          if (file.length() > maxLogBytes) {
            file.renameTo(File(file.parentFile, "${file.name}.1"))
          }
          file.appendText(
            LAUNCH_JSON.encodeToString(SimulatorLaunchRecordV1.serializer(), record) + "\n",
          )
        }
      }
        .onFailure { onLog("serve: launch log ${file.name}: $it") }
    }
  }

  @Synchronized
  fun snapshot(appId: String? = null, limit: Int = keep): SimulatorLaunchesV1 =
    SimulatorLaunchesV1(
      launches = recent.filter { appId == null || it.appId == appId }.take(limit),
      expectedMillis =
        learned
          .filterKeys { appId == null || it.substringBefore('/') == appId }
          .toSortedMap()
          .mapValues { (_, phases) ->
            phases.entries
              .sortedBy { it.key.ordinal }
              .associate { it.key.id to it.value.roundToLong() }
          },
    )

  private fun remember(record: SimulatorLaunchRecordV1) {
    recent.addFirst(record)
    while (recent.size > keep) recent.removeLast()
    if (record.outcome != "live") return
    val phases = learned.getOrPut(key(record.appId, record.mode, record.wake)) { HashMap() }
    for (p in record.phases) {
      val phase = SimulatorBootPhase.entries.firstOrNull { it.id == p.phase } ?: continue
      val took = p.durationMillis ?: continue
      if (phase !in SimulatorBootPhase.COUNTED) continue
      // A moving average: recent launches count most, as a runner's caches warm and builds change.
      phases[phase] = phases[phase]?.let { it + ALPHA * (took - it) } ?: took.toDouble()
    }
  }

  private fun key(appId: String, mode: String, wake: Boolean) =
    "$appId/$mode" + if (wake) "/wake" else ""

  companion object {
    const val ALPHA = 0.3
  }
}
