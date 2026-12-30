package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.simulator.launch.AppDataArchive
import java.io.File
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Where a session is. [holdsMemory] stages have a running process tree; the others cost nothing but
 * their bookkeeping.
 */
enum class SimulatorStage(
  val id: String,
  val step: Int,
  val holdsMemory: Boolean,
  val ended: Boolean = false,
) {
  /** Waiting for a boot slot or for memory: see [SimulatorSessions.Capacity]. */
  QUEUED("queued", 0, holdsMemory = false),
  STARTING("starting", 1, holdsMemory = true),
  CONVERTING("converting", 2, holdsMemory = true),
  BOOTING("booting", 3, holdsMemory = true),
  LIVE("live", 4, holdsMemory = true),
  /** Frozen (`SIGSTOP`): no CPU, memory kept, back to [LIVE] in ~40 ms on any input. */
  PAUSED("paused", 4, holdsMemory = true),
  /**
   * Its process ended to free memory for someone else, its activities' saved state kept: the next
   * input boots it again (through the queue) and restores that state.
   */
  HIBERNATED("hibernated", 4, holdsMemory = false),
  FAILED("failed", 4, holdsMemory = false, ended = true),
  CLOSED("closed", 4, holdsMemory = false, ended = true);

  val booting: Boolean
    get() = this == STARTING || this == CONVERTING || this == BOOTING

  companion object {
    const val STEPS = 4
  }
}

/**
 * The server's simulator sessions: one [SimulatorProcess] each — one simulator, or a paired phone
 * and watch — for one registered app in one [SimulatorMode].
 *
 * **Who may drive one** is a capability: [Session.secret], 32 random bytes held only by its
 * starter.
 *
 * **What one costs**, measured on the released CLI (`docs/design/SIMULATOR.md`): a phone or watch
 * is two JVMs (the CLI's, ~85 MB, and the simulator's, ~450 MB for a trivial app and around 1 GB
 * for a real Compose one), a paired session three; about 10% of a core idle, 20% while a viewer
 * pulls 4 frames a second, **nothing while paused**. A boot is the expensive moment: four at once
 * on four cores took 12.5 s each instead of 5 s. So the pool is shaped by three resources, not a
 * count:
 *
 * * **Boots** run [Capacity.maxConcurrentBoots] at a time; the rest wait as [SimulatorStage.QUEUED]
 *   with their position.
 * * **Memory** is admitted against [Capacity.memoryBudgetMb], each session charged its measured RSS
 *   once it has one, and before that the running average for its app and mode ([estimateMb]).
 * * **Idle time** is tiered. Nobody watching for [pauseHiddenMillis] (a hidden tab, a closed one),
 *   or nobody touching it for [pauseIdleMillis]: **paused**. Paused for [hibernateAfterMillis], or
 *   memory short for a new session (the least recently used paused one first): **hibernated**, its
 *   process ended and each device's screen and saved state kept. No input for [idleMillis], no
 *   viewer, or past its deadline: **ended** — except a signed-in page's session
 *   ([Session.resumable]), which is hibernated instead and kept for [keepHibernatedMillis], so the
 *   launch's URL brings it back where it was; its time asleep does not count against its deadline.
 *
 * Fairness: an owner has at most [Capacity.maxPerOwner] sessions (a new one replaces their oldest),
 * an embedded app its own `maxConcurrentSessions`, and the queue holds [Capacity.maxQueued]. Guests
 * ([Session.guest]) are fewer and shorter: [Capacity.maxGuestUsers] of them at once, one session
 * each, of at most [Capacity.guestSessionMinutes], ended rather than kept asleep, and ended first
 * when a member's session would otherwise wait for room. One sweeper thread runs every
 * [sweepMillis].
 */
class SimulatorSessions(
  private val registry: SimulatorAppRegistry,
  internal val runtime: SimulatorRuntime,
  private val clock: () -> Long = System::currentTimeMillis,
  val capacity: Capacity = Capacity(),
  private val idleMillis: Long = TimeUnit.MINUTES.toMillis(10),
  private val pauseIdleMillis: Long = TimeUnit.MINUTES.toMillis(2),
  private val pauseHiddenMillis: Long = TimeUnit.SECONDS.toMillis(10),
  /** How long a session stays frozen (holding its memory) before its process is ended. */
  private val hibernateAfterMillis: Long = TimeUnit.MINUTES.toMillis(2),
  /** How long a [Session.resumable] session is kept asleep for its launch to come back to. */
  private val keepHibernatedMillis: Long = TimeUnit.HOURS.toMillis(24),
  private val detachedGraceMillis: Long = TimeUnit.SECONDS.toMillis(60),
  /** How long a session may take to its first frame: a first conversion is minutes. */
  private val bootTimeoutMillis: Long = TimeUnit.MINUTES.toMillis(10),
  /** Frames are taken at most this often per device right after input, however many sockets ask. */
  internal val frameIntervalMillis: Long = 33,
  private val sweepMillis: Long = TimeUnit.SECONDS.toMillis(5),
  /** How a session's process tree is measured; Linux `/proc` by default. */
  private val meter: (List<Long>) -> ProcessMeter.Sample? = ProcessMeter::sample,
  private val onLog: (String) -> Unit = { System.err.println(it) },
  /** Every launch's phases: logged for analysis, and learned from for the next one's progress. */
  val timings: SimulatorLaunchTimings = SimulatorLaunchTimings(onLog = onLog),
  /**
   * Where hosts an operator allowed with `hosts` are written for the host's egress proxy to let
   * through too (`SIM_EGRESS_GRANTS`); null when there is no such proxy, or it reads none.
   */
  private val egressGrants: SimulatorEgressGrants? = null,
  /** The on-device model every session's apps share (`SIM_GENAI_URL`); null for none. */
  private val sharedModel: SimulatorSharedModel? = null,
  /** App data people keep between their sessions ([Session.keepAs]); null keeps none. */
  private val kept: SimulatorKeptData? = null,
  /** What runs a session that names no backend, of an app that names none; null the simulator. */
  private val defaultBackend: String? = null,
) : AutoCloseable {

  /** What this host lends the simulator. */
  data class Capacity(
    /** Running process trees, whatever their size. */
    val maxSessions: Int = DEFAULT_MAX_SESSIONS,
    /** The memory running sessions may hold together, in MB. */
    val memoryBudgetMb: Long = defaultMemoryBudgetMb(),
    /** Boots at once: a boot saturates about one core for several seconds. */
    val maxConcurrentBoots: Int = (Runtime.getRuntime().availableProcessors() / 2).coerceAtLeast(1),
    /** Sessions waiting to boot, beyond which a start is refused (429). */
    val maxQueued: Int = 8,
    /** Sessions one owner (an account, or the operator) holds at once. */
    val maxPerOwner: Int = 2,
    /**
     * Guests ([Session.guest]) with an open session at once; 0 admits none. A guest holds one
     * session at a time, for at most [guestSessionMinutes], never kept asleep for later, and is the
     * first ended when a member's session needs the room.
     */
    val maxGuestUsers: Int = 0,
    val guestSessionMinutes: Int = 5,
  )

  enum class Kind {
    PAGE,
    EMBED,
  }

  class Session
  internal constructor(
    val id: String,
    val secret: String,
    val appId: String,
    val mode: SimulatorMode,
    val kind: Kind,
    val tier: SimulatorControlPolicy.Tier,
    /** The signed-in account or the operator; null for an embed. */
    val ownerKey: String?,
    val createdAtMillis: Long,
    deadlineMillis: Long,
    internal val launch: SimulatorLaunch,
    /** The app's test devices and data ([SimulatorFixture]), applied on every start. */
    internal val fixture: List<SimulatorFixture.Step> = emptyList(),
    /** The app's test devices' answers ([SimulatorResponders]); null for none. */
    internal val responders: SimulatorResponders.Engine? = null,
    /** The release it runs ([SimulatorReleaseSource]); null for an uploaded APK. */
    val version: String? = null,
    /** Started by a guest ([SimulatorGuests]): the guest limits apply. */
    val guest: Boolean = false,
    /**
     * A PR build's deep link ([SimulatorStartLink]), opened once on its first boot; null for none.
     */
    internal val startLink: String? = null,
    /**
     * The account ([SimSignedIn.id]) whose kept app data it starts from, and leaves its own for
     * ([SimulatorKeptData]); null for a session that keeps none.
     */
    internal val keepAs: String? = null,
    /**
     * Whether it runs on what a start that names no backend gets: its first screen is then the
     * app's picture ([onStartupFrame]).
     */
    internal val usualBackend: Boolean = true,
    /**
     * Whether its [backend] hands out the app's data and screen ([SimulatorBackendV1.restores]).
     */
    private val restores: Boolean = true,
  ) {
    /** Whether its app data is still to be kept: not once told to forget, or refused what was. */
    @Volatile internal var keeping: Boolean = keepAs != null

    /** What became of the kept data it asked for; null when it asked for none. */
    @Volatile
    var kept: SimulatorKeptStateV1? = null
      internal set

    /** Set once by the [SimulatorSessions.close] that ends it, under [closeLock]. */
    internal var closing = false
    internal val closeLock = Any()

    /** Sessions in the order they were asked for. */
    internal val order = STARTED.incrementAndGet()

    /**
     * When it ends, however busy. A [resumable] session's time asleep does not count: each wake
     * from [SimulatorStage.HIBERNATED] moves this on by as long as it slept.
     */
    @Volatile
    var deadlineMillis: Long = deadlineMillis
      internal set

    /**
     * A launch its owner can come back to: a signed-in page's, not an anonymous embed's. Idle or
     * abandoned, it is hibernated rather than ended, and its page's `?launch=` URL wakes it. Not an
     * adb device: what adb installed and pushed would not come back. Nor one on a [backend] that
     * has no saved state to come back to.
     */
    val resumable: Boolean
      get() = owned && sleeps

    /**
     * Whether it can be hibernated: not a guest's, whose place it would hold, nor an adb device.
     */
    internal val sleeps: Boolean
      get() = !guest && !launch.adb && restores

    /** A signed-in member's own session on the service's page, and no adb device. */
    private val owned: Boolean
      get() = kind == Kind.PAGE && ownerKey != null && !guest && !launch.adb

    /** What runs the app when it is not the simulator ([SimulatorLaunch.backend]). */
    val backend: String?
      get() = launch.backend

    /** What each device's backend said it can do as it came up; none from the simulator. */
    internal val capabilities = ConcurrentHashMap<SimulatorDevice, SimulatorCapabilities>()

    /** Whether [device] has [cmd], by what its backend says: the simulator has them all. */
    fun answers(device: SimulatorDevice, cmd: String): Boolean =
      capabilities[device]?.let { cmd in it.commands } ?: true

    /** Whether any of its devices has [cmd]. */
    fun answers(cmd: String): Boolean = devices.any { answers(it, cmd) }

    /**
     * Whether its viewer may read the app's log: the operator, and a signed-in member in a session
     * of their own. Not a guest, nor an embed's visitor.
     */
    val readsLogs: Boolean
      get() = tier == SimulatorControlPolicy.Tier.OPERATOR || owned

    /**
     * Whether its viewer may set the watch's own network: anyone on the service's page, not an
     * embed's visitor. Not of an app its owner keeps without a network (`offline`, `captive`): its
     * connections are real, and a watch's Wi-Fi or LTE would open them.
     */
    val setsWatchNetwork: Boolean
      get() =
        kind == Kind.PAGE &&
          SimulatorDevice.WATCH in devices &&
          launch.network.split(',').none { it.trim() in setOf("offline", "captive") }

    /** Its link for an agent, and who is driving it. */
    internal val sharing = SimulatorSharing()

    @Volatile
    var stage: SimulatorStage = SimulatorStage.QUEUED
      internal set

    @Volatile
    var stageAtMillis: Long = createdAtMillis
      internal set

    /**
     * Its current launch's phases ([SimulatorBootPhase]): from its request, or from the input that
     * woke it, to live.
     */
    @Volatile
    var timeline: SimulatorLaunchTimeline = SimulatorLaunchTimeline(createdAtMillis)
      internal set

    @Volatile
    var failureCode: String? = null
      internal set

    /** Why it failed, fit for whoever is looking: no host paths. */
    @Volatile
    var failureReason: String? = null
      internal set

    /** The process's stderr when it failed, for the operator only. */
    @Volatile
    var diagnostics: List<String> = emptyList()
      internal set

    /** Measured resident memory of its process tree, MB; null before the first sample. */
    @Volatile
    var rssMb: Long? = null
      internal set

    /** CPU over the last sample interval, percent of one core. */
    @Volatile
    var cpuPercent: Double? = null
      internal set

    /** Times it was paused, hibernated and woken: what the tiers actually did. */
    val pauses = AtomicInteger(0)
    val hibernations = AtomicInteger(0)

    /** The `genai` prompts [sharedModel] is answering, by device and `promptId`. */
    internal val prompts: MutableSet<Pair<SimulatorDevice, Int>> = ConcurrentHashMap.newKeySet()

    @Volatile internal var process: SimulatorProcess? = null
    /** The last command anyone sent: what idleness is measured from. */
    @Volatile internal var lastInputMillis: Long = createdAtMillis
    /** The last sign of a client at all (a command, a status read, a socket). */
    @Volatile internal var lastActivityMillis: Long = createdAtMillis
    @Volatile internal var detachedSinceMillis: Long? = createdAtMillis
    @Volatile internal var hiddenSinceMillis: Long? = createdAtMillis
    internal val sockets = AtomicInteger(0)
    /** Commands running now: a session someone is waiting on is never abandoned. */
    internal val inFlight = AtomicInteger(0)
    internal val visibleSockets = AtomicInteger(0)
    /** Whether it is an adb device ([SimulatorSessions.connectAdb]). */
    val adb: Boolean
      get() = launch.adb

    internal val ready = ConcurrentHashMap.newKeySet<SimulatorDevice>()
    internal val readyLock = java.util.concurrent.locks.ReentrantLock()
    internal val readySignal: java.util.concurrent.locks.Condition = readyLock.newCondition()
    internal val frames = ConcurrentHashMap<SimulatorDevice, Frame>()
    internal val dirtyVersion = ConcurrentHashMap<SimulatorDevice, AtomicLong>()
    internal val capturedDirtyVersion = ConcurrentHashMap<SimulatorDevice, Long>()
    internal val lastChangeAt = ConcurrentHashMap<SimulatorDevice, Long>()
    /**
     * Frames of a device's other displays ([sideFrame]), shown beside its own: a phone's AI
     * glasses. Keyed by device and display id.
     */
    internal val sideFrames = ConcurrentHashMap<Pair<SimulatorDevice, Int>, Frame>()
    internal val sideCapturedDirtyVersion = ConcurrentHashMap<Pair<SimulatorDevice, Int>, Long>()
    /** The video of each device, and of its other displays by id ([video]). */
    internal val videos = ConcurrentHashMap<Pair<SimulatorDevice, Int?>, SimulatorVideo>()
    @Volatile internal var supportsVideo: Boolean = true
    @Volatile internal var supportsJpeg: Boolean = true
    @Volatile internal var supportsAudio: Boolean = true
    internal val frameLocks = SimulatorDevice.entries.associateWith { Any() }
    internal val listeners = ConcurrentHashMap.newKeySet<(SimulatorDevice, JsonObject) -> Unit>()
    internal val displays = ConcurrentHashMap<SimulatorDevice, Display>()
    /**
     * Each device's displays when it has more than its own, as its `info` lists them, its own
     * first: a phone's connected AI glasses (`ProjectionDisplay`), or an external display.
     */
    internal val displayLists = ConcurrentHashMap<SimulatorDevice, List<ShownDisplay>>()
    /**
     * The display a device's view shows and its input goes to ([view]); a device absent here shows
     * its own.
     */
    internal val viewDisplay = ConcurrentHashMap<SimulatorDevice, Int>()
    /** Each device's screen as Remote Compose documents, for [recordings]. */
    internal val remoteDisplays = ConcurrentHashMap<SimulatorDevice, SimulatorRemoteDisplay>()
    /**
     * The session's recordings (`.rcrec`, [SimulatorSessionRecording]) by id, for its viewers to
     * download; deleted when the session closes.
     */
    internal val recordings = ConcurrentHashMap<String, java.io.File>()
    /** A hibernated session's top activity and its saved state, per device. */
    internal val restore = ConcurrentHashMap<SimulatorDevice, Pair<String, String>>()
    /** A handed-over session's display settings, applied once as it first boots. */
    internal val restoreDisplay = ConcurrentHashMap<SimulatorDevice, HandedOver>()
    @Volatile internal var cpuSample: Pair<Long, Double>? = null
    @Volatile internal var resuming = false
    /** When it first went live from a fresh boot (not a wake); null until then. */
    @Volatile internal var firstLiveAtMillis: Long? = null
    /** The devices whose startup screen it has offered ([onStartupFrame]). */
    internal val startupOffered = ConcurrentHashMap.newKeySet<SimulatorDevice>()
    /** Responder firings due, in order; one drain at a time sends them. */
    internal val responses =
      java.util.concurrent.ConcurrentLinkedQueue<SimulatorResponders.Engine.Firing>()
    internal val draining = java.util.concurrent.atomic.AtomicBoolean(false)

    /** Deferred devices nobody has asked to start yet ([SimulatorSessions.startDevice]). */
    internal val waiting: MutableSet<SimulatorDevice> =
      ConcurrentHashMap.newKeySet<SimulatorDevice>().apply { addAll(launch.deferred) }

    /** Devices asked for after the launch, booting: not yet on screen. */
    internal val startingDevices: MutableSet<SimulatorDevice> =
      ConcurrentHashMap.newKeySet<SimulatorDevice>()

    /**
     * Of [startingDevices], those holding one of the pool's boot slots: each counts against
     * [Capacity.maxConcurrentBoots] like a booting session.
     */
    internal val bootingDevices: MutableSet<SimulatorDevice> =
      ConcurrentHashMap.newKeySet<SimulatorDevice>()

    /** Why a device asked for later could not start, by device, until it is asked again. */
    internal val deviceFailures = ConcurrentHashMap<SimulatorDevice, String>()

    /** Setups given as deferred devices started, in place of the launch's: kept for a wake. */
    internal val setupOverrides = ConcurrentHashMap<SimulatorDevice, SimulatorDeviceSetup>()

    /** The display [device] runs: the profile its setup names, else the device's default. */
    internal fun profile(device: SimulatorDevice): SimulatorDeviceProfile =
      SimulatorDeviceProfile.of((setupOverrides[device] ?: launch.setups[device])?.profile)
        ?: SimulatorDeviceProfile.default(device)

    /** Bumped when a device joins the screen: a viewer is sent the new lane. */
    internal val laneVersion = AtomicInteger(0)

    /** The devices on screen: the launch's, but for those deferred and not yet up. */
    val devices: List<SimulatorDevice>
      get() = mode.devices.filter { it !in waiting && it !in startingDevices }

    /**
     * Each of the mode's devices: `waiting` (deferred, not asked for), `starting` (asked for, not
     * on screen yet) or `running` (on screen; the session's own stage says how it is).
     */
    fun deviceStates(): Map<SimulatorDevice, String> =
      mode.devices.associateWith {
        when (it) {
          in waiting -> "waiting"
          in startingDevices -> "starting"
          else -> "running"
        }
      }

    fun displayOf(device: SimulatorDevice): Display? = displays[device]
  }

  data class Display(val widthPx: Int, val heightPx: Int, val round: Boolean)

  /** One of a device's displays a viewer can switch its view to. */
  data class ShownDisplay(val id: Int, val name: String, val widthPx: Int, val heightPx: Int)

  data class Frame(
    val device: SimulatorDevice,
    val seq: Long,
    /**
     * Base64-encoded image payload in [codec] format (kept named `pngBase64` for compatibility).
     */
    val pngBase64: String,
    val widthPx: Int,
    val heightPx: Int,
    val digest: String,
    val takenAtMillis: Long,
    val codec: String = "png",
    /** True when [digest] came from raw pixels (supports `ifNoneMatch` on `screenshot`). */
    val rawDigest: Boolean = false,
    /** For a [sideFrame], the display it shows; null for the device's view. */
    val display: Int? = null,
    /** Of a [video] unit: whether a decoder can start from it. */
    val key: Boolean = false,
  ) {
    /** Decoded image bytes, cached once across binary WebSocket viewers and REST callers. */
    val bytes: ByteArray by
      lazy(LazyThreadSafetyMode.PUBLICATION) { Base64.getDecoder().decode(pngBase64) }
  }

  /** One pulled audio level + optional 16-bit LE PCM slice from a simulator device. */
  data class AudioChunk(
    val device: SimulatorDevice,
    val playing: Boolean,
    val level: Double,
    val seq: Long,
    val sampleRate: Int,
    val channels: Int,
    val pcm16: ByteArray,
    val pcmBase64: String? = null,
  )

  sealed interface Started {
    data class Ok(val session: Session) : Started

    data class Invalid(val status: Int, val code: String, val reason: String) : Started

    data class Busy(val reason: String) : Started

    data class Unavailable(val code: String, val reason: String) : Started
  }

  private val sessions = ConcurrentHashMap<String, Session>()
  /** Sessions waiting for a boot, oldest first. Guarded by `this`. */
  private val queue = ArrayDeque<Session>()
  private val starter = Executors.newCachedThreadPool { r ->
    Thread(r, "simulator-start").apply { isDaemon = true }
  }
  private val sweeper: ScheduledExecutorService = Executors.newSingleThreadScheduledExecutor { r ->
    Thread(r, "simulator-sweep").apply { isDaemon = true }
  }
  /** Waits out responders' `delayMs`; the sends themselves run on [starter]. */
  private val responder: ScheduledExecutorService =
    Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "simulator-respond").apply { isDaemon = true }
    }
  /**
   * Closed sessions whose app data is being kept: each holds its simulator until it is, and then
   * completes with why it was not, or null.
   */
  private val savings = ConcurrentHashMap<Session, CompletableFuture<String?>>()
  private val seq = AtomicLong(0)
  /** Running average RSS per `appId/mode`, MB: what the next such session is charged up front. */
  private val estimates = ConcurrentHashMap<String, Double>()

  init {
    // An APK a queued, live, paused or hibernated session will boot again is kept on re-upload.
    registry.apksInUse = {
      (sessions.values.filter { !it.stage.ended } + savings.keys)
        .flatMap { it.launch.apks.values }
        .toSet()
    }
    sweeper.scheduleWithFixedDelay(
      { runCatching { sweep() }.onFailure { onLog("serve: simulator sweep: $it") } },
      sweepMillis,
      sweepMillis,
      TimeUnit.MILLISECONDS,
    )
  }

  val maxSessions: Int
    get() = capacity.maxSessions

  fun get(id: String): Session? = sessions[id]

  /**
   * Whether the pool still holds [session]: once closed it is never booted, woken or hibernated.
   */
  private fun isOpen(session: Session): Boolean = sessions[session.id] === session

  fun authorized(id: String, secret: String?): Session? {
    val session = sessions[id] ?: return null
    if (secret == null) return null
    return session.takeIf { MessageDigest.isEqual(it.secret.toByteArray(), secret.toByteArray()) }
  }

  /** The session [token] was made to share ([SimulatorSharing.invite]), for an agent. */
  fun shared(id: String, token: String?): Session? =
    sessions[id]?.takeIf { it.sharing.admits(token) }

  fun all(): List<Session> = sessions.values.sortedBy { it.createdAtMillis }

  /** What [appId] in [mode] is charged before it has been measured, MB. */
  fun estimateMb(
    appId: String,
    mode: SimulatorMode,
    adb: Boolean = false,
    backend: String? = null,
  ): Long =
    estimates[estimateKey(appId, mode, adb, backend)]?.toLong()
      ?: (BACKEND_ESTIMATE_MB * mode.devices.size).takeIf { backend != null }
      ?: (DEFAULT_ESTIMATE_MB.getValue(mode) + if (adb) ADB_ESTIMATE_MB else 0)

  /** An adb device is its simulator and `android-simulator` beside it, so it is learned apart. */
  private fun estimateKey(
    appId: String,
    mode: SimulatorMode,
    adb: Boolean,
    backend: String?,
  ): String = "$appId/${mode.id}" + (if (adb) "/adb" else "") + backend?.let { "/$it" }.orEmpty()

  /**
   * What [s] counts against the budget: its measured memory (or, before that, the estimate), but
   * never less than its app's `memoryMb` reserves.
   */
  private fun chargeMb(s: Session): Long =
    maxOf(s.rssMb ?: estimateMb(s.appId, s.mode, s.adb, s.backend), s.launch.reservedMb)

  /**
   * Why [setups] and [deferred] do not fit [mode] on this runtime, or null when they do: each names
   * one of the mode's devices, a profile of that device, an API level the runtime has, and at least
   * one device starts at once.
   */
  internal fun invalidDevices(
    mode: SimulatorMode,
    setups: Map<SimulatorDevice, SimulatorDeviceSetup>,
    deferred: Set<SimulatorDevice>,
  ): Started.Invalid? {
    fun invalid(reason: String) = Started.Invalid(422, "simulator_devices_invalid", reason)
    (setups.keys + deferred)
      .firstOrNull { it !in mode.devices }
      ?.let {
        return invalid("${mode.id} has no ${it.id}")
      }
    if (deferred.containsAll(mode.devices)) return invalid("at least one device starts at once")
    val sdks by lazy { runtime.sdks() }
    for ((device, setup) in setups) {
      setup.profile?.let { id ->
        if (SimulatorDeviceProfile.of(id)?.device != device) {
          return invalid(
            "${device.id} has no profile $id: it has " +
              SimulatorDeviceProfile.forDevice(device).map { it.id },
          )
        }
      }
      setup.sdk?.let { sdk ->
        if (sdk !in sdks) return invalid("API level $sdk is not offered here: $sdks")
      }
    }
    return null
  }

  /**
   * Why a session on [backend] cannot be [mode] with [setups], or null when it can (always, with
   * none): one device it can be, or a pair where it has those, at its own API level.
   */
  private fun refusedBackend(
    backend: String?,
    mode: SimulatorMode,
    setups: Map<SimulatorDevice, SimulatorDeviceSetup>,
    adb: Boolean = false,
    /** Whether it starts from app data, or leaves its own for the next. */
    restores: Boolean = false,
  ): Started? {
    if (backend == null) return null
    fun invalid(reason: String) = Started.Invalid(422, "simulator_backend_invalid", reason)
    val offered = runtime.backends()
    val chosen =
      offered.firstOrNull { it.id == backend }
        ?: return invalid("no backend $backend here: it has ${offered.map { it.id }}")
    chosen.unavailable?.let {
      return Started.Unavailable("simulator_backend_unavailable", "$backend cannot run here: $it")
    }
    val sdk = setups.values.firstNotNullOfOrNull { it.sdk }
    val undrawn =
      setups.values.firstNotNullOfOrNull { setup ->
        SimulatorDeviceProfile.of(setup.profile)?.takeIf { SimulatorBackends.lacks(backend, it) }
      }
    return when {
      adb -> invalid("an adb device runs on the simulator only")
      restores && !chosen.restores -> invalid("a session on $backend starts afresh")
      mode.devices.size != 1 && !chosen.pairs -> invalid("a session on $backend is one device")
      mode.devices.any { it.id !in chosen.devices } ->
        invalid("$backend is one of ${chosen.devices}, not ${mode.id}")
      undrawn != null -> invalid("$backend has no such display: ${undrawn.label}")
      sdk != null && sdk != chosen.sdk -> invalid("$backend runs API level ${chosen.sdk} only")
      else -> null
    }
  }

  /**
   * Whether a session that names no backend may run on another than the simulator: the page's
   * engine menu then starts on "Automatic" ([simulatorViewerBody]). [build] is the default of the
   * project whose build the page is for ([SimulatorProjectConfig.backend]).
   */
  fun choosesBackend(build: String? = null): Boolean =
    listOfNotNull(defaultBackend, build)
      .plus(registry.list().mapNotNull { it.config.backend })
      .any { it != SimulatorBackends.SIMULATOR }

  /**
   * What runs a session that asked for [asked]: that, or where it named nothing the default,
   * [configured] or else the server's. A default is no promise: null, the simulator, for a session
   * it could not run, or not as the app was set up ([needsSimulator], a reason). One asked for by
   * name is never replaced; [refusedBackend] says why it cannot be.
   */
  private fun backendOf(
    asked: String?,
    configured: String?,
    appId: String,
    mode: SimulatorMode,
    setups: Map<SimulatorDevice, SimulatorDeviceSetup>,
    adb: Boolean = false,
    restores: Boolean = false,
    needsSimulator: (default: String) -> String?,
  ): String? {
    if (asked != null) return asked.takeIf { it != SimulatorBackends.SIMULATOR }
    val default =
      (configured ?: defaultBackend)?.takeIf { it != SimulatorBackends.SIMULATOR } ?: return null
    val why =
      when (val refused = refusedBackend(default, mode, setups, adb, restores)) {
        null -> needsSimulator(default)
        is Started.Invalid -> refused.reason
        is Started.Unavailable -> refused.reason
        else -> "$refused"
      } ?: return default
    onLog("serve: simulator: $appId ${mode.id} runs on the simulator, not $default: $why")
    return null
  }

  /**
   * Whether a session that named nothing would run where one that asked for [asked] does. Not known
   * of a default asked for by name, which runs even what [backendOf] would keep off it.
   */
  private fun isUsual(asked: String?, configured: String?): Boolean =
    asked == null ||
      asked == SimulatorBackends.SIMULATOR && (configured ?: defaultBackend ?: asked) == asked

  /** Whether [backend], null for the simulator, has [SimulatorBackendV1.restores]. */
  private fun restores(backend: String?): Boolean =
    backend == null || runtime.backends().any { it.id == backend && it.restores }

  /** Whether a session on [backend], null for the simulator, can start from data of [layout]. */
  private fun readable(layout: AppDataArchive.Layout, backend: String?): Boolean =
    when (layout) {
      AppDataArchive.Layout.APKSIM -> backend != null
      AppDataArchive.Layout.SIMULATOR -> true
      AppDataArchive.Layout.SIMULATOR_WITH_KEYS -> backend == null
    }

  fun start(
    appId: String,
    mode: SimulatorMode,
    kind: Kind,
    tier: SimulatorControlPolicy.Tier,
    ownerKey: String?,
    /** One of the app's releases ([SimulatorAppV1.versions]); null runs its current APKs. */
    version: String? = null,
    /** A guest's session ([Capacity.maxGuestUsers]); [ownerKey] then names the guest. */
    guest: Boolean = false,
    /** Each device's display and API level, where not the defaults. */
    setups: Map<SimulatorDevice, SimulatorDeviceSetup> = emptyMap(),
    /** Devices that start only when asked ([startDevice]). */
    deferred: Set<SimulatorDevice> = emptySet(),
    /** Each device's state to resume from: a session handed over from another machine. */
    resume: Map<SimulatorDevice, HandedOver> = emptyMap(),
    /**
     * An adb device ([SimulatorAppConfig.adb]): a page session of an account the app names, which
     * approved this one ([SimulatorAdbApprovals]).
     */
    adb: Boolean = false,
    /**
     * What runs it: one of [SimulatorRuntime.backends], or [SimulatorBackends.SIMULATOR]. Null is
     * the app's default ([SimulatorAppConfig.backend]) or the server's, where that can run it.
     */
    backend: String? = null,
    /**
     * Start from the app data this account ([SimSignedIn.id]) kept of the app, and keep what this
     * session leaves. It ends the account's other session doing so: there is one copy.
     */
    keepAs: String? = null,
  ): Started {
    sweep()
    val app =
      registry.get(appId) ?: return Started.Invalid(404, "simulator_app_unknown", "no app $appId")
    val release = version?.let { wanted ->
      app.versions.firstOrNull { it.version == wanted }
        ?: return Started.Invalid(
          422,
          "simulator_version_unknown",
          "$appId has no version $wanted: it has ${app.versions.map { it.version }.ifEmpty { listOf("none") }}",
        )
    }
    val installed = release?.apks ?: app.apks
    if (adb) {
      fun refused(status: Int, why: String) = Started.Invalid(status, "simulator_adb_refused", why)
      val login = ownerKey?.takeIf { it.startsWith("github:") }?.removePrefix("github:")
      if (kind != Kind.PAGE || guest || login == null || !app.config.allowsAdb(login)) {
        return refused(403, "$appId does not allow adb to this account")
      }
      if (mode.devices.size != 1 || deferred.isNotEmpty() || resume.isNotEmpty()) {
        return refused(422, "an adb session is one device, started afresh")
      }
    }
    if (keepAs != null) {
      fun refused(why: String) = Started.Invalid(422, "simulator_keep_refused", why)
      when {
        kept == null -> return refused("this server keeps no app data")
        kind != Kind.PAGE || guest || adb ->
          return refused("app data is kept for a member's own session on the page")
        backend != null && backend != SimulatorBackends.SIMULATOR && !restores(backend) ->
          return refused("a session on $backend keeps no app data")
      }
    }
    invalidDevices(mode, setups, deferred)?.let {
      return it
    }
    if (mode.id !in (release?.modes ?: app.modes)) {
      return Started.Invalid(
        422,
        "simulator_mode_unavailable",
        "$appId cannot run ${mode.id}: it has ${installed.map { it.device }.ifEmpty { listOf("no") }} APK(s)",
      )
    }
    val apks =
      mode.devices.associateWith {
        registry.apkFile(appId, it, release?.version)
          ?: return Started.Invalid(422, "simulator_mode_unavailable", "$appId has no ${it.id} APK")
      }
    val fixture =
      when (
        val parsed =
          app.config.fixture?.let { SimulatorFixture.steps(it, mode.devices) }
            ?: SimulatorFixture.Parsed.Ok(emptyList())
      ) {
        is SimulatorFixture.Parsed.Ok -> parsed
        // Checked when the app was registered; a policy that has since narrowed refuses it here.
        is SimulatorFixture.Parsed.Invalid ->
          return Started.Invalid(422, "simulator_fixture_invalid", parsed.reason)
      }
    val responders =
      when (
        val parsed =
          app.config.responders?.let { SimulatorResponders.rules(it, mode.devices) }
            ?: SimulatorResponders.Parsed.Ok(emptyList())
      ) {
        is SimulatorResponders.Parsed.Ok ->
          parsed.rules.takeIf { it.isNotEmpty() }?.let { SimulatorResponders.Engine(it, clock) }
        is SimulatorResponders.Parsed.Invalid ->
          return Started.Invalid(422, "simulator_responders_invalid", parsed.reason)
      }
    when (val availability = runtime.availability()) {
      is SimulatorRuntime.Availability.Unavailable ->
        return Started.Unavailable(availability.code, availability.reason)
      SimulatorRuntime.Availability.Ready -> Unit
    }
    if (adb) {
      runtime.adbUnavailableReason()?.let {
        return Started.Unavailable("simulator_adb_unavailable", it)
      }
    }
    val restores = resume.isNotEmpty() || keepAs != null
    val handed = resume.values.mapNotNull { it.data }.map(AppDataArchive::layoutOf)
    val engine =
      backendOf(backend, app.config.backend, appId, mode, setups, adb, restores) { default ->
        when {
          // Whose it is on another session's leaving may still change: [keptLaunch] looks again.
          handed.any { !readable(it, default) } ||
            keepAs != null &&
              kept?.layouts(keepAs, appId, mode.devices).orEmpty().any { !readable(it, default) } ->
            "its app data is encrypted with the simulator's keys"
          app.config.httpProxy != null || app.config.proxyCaPem != null -> "it has its own proxy"
          else -> needsSimulator(default, fixture, responders, apks.values)
        }
      }
    refusedBackend(engine, mode, setups, adb, restores)?.let {
      return it
    }
    if (handed.any { !readable(it, engine) }) {
      return Started.Invalid(
        422,
        "simulator_handoff_refused",
        "the app data handed over is another engine's, which ${engine ?: "the simulator"} cannot read",
      )
    }
    val needMb =
      maxOf(
        estimateMb(appId, mode, adb, engine),
        (app.config.memoryMb ?: 0).toLong() * apks.size.coerceAtLeast(1),
      )
    if (needMb > capacity.memoryBudgetMb) {
      return Started.Unavailable(
        "simulator_too_large",
        "$appId in ${mode.id} needs about $needMb MB; this server lends the " +
          "simulator ${capacity.memoryBudgetMb} MB",
      )
    }
    val now = clock()
    val minutes =
      (if (kind == Kind.EMBED) app.config.embed.maxSessionMinutes else app.config.maxSessionMinutes)
        .let { if (guest) minOf(it, capacity.guestSessionMinutes) else it }
        .let { if (adb) minOf(it, SimulatorAppConfig.MAX_ADB_SESSION_MINUTES) else it }
    val replaced = mutableListOf<Session>()
    val session =
      synchronized(this) {
        val open = sessions.values.filter { !it.stage.ended }
        if (kind == Kind.EMBED) {
          val embedded = open.count { it.appId == appId && it.kind == Kind.EMBED }
          if (embedded >= app.config.embed.maxConcurrentSessions) {
            return Started.Busy("$appId is already running in $embedded embedded session(s)")
          }
        }
        if (ownerKey != null) {
          guestRefusal(open, ownerKey, guest)?.let {
            return Started.Busy(it)
          }
          // An owner's new session replaces their oldest: a reload, a second tab, a mode switch.
          val theirs = open.filter { it.ownerKey == ownerKey }.sortedBy { it.createdAtMillis }
          replaced += theirs.take((theirs.size - perOwner(guest) + 1).coerceAtLeast(0))
        }
        if (keepAs != null) {
          replaced += open.filter { it.keeps(keepAs, appId) && it !in replaced }
        }
        if (queue.size >= capacity.maxQueued) {
          return Started.Busy("${queue.size} simulator sessions are already waiting on this server")
        }
        Session(
            id = token(16),
            secret = token(32),
            appId = appId,
            mode = mode,
            kind = kind,
            tier = tier,
            ownerKey = ownerKey,
            createdAtMillis = now,
            deadlineMillis = now + TimeUnit.MINUTES.toMillis(minutes.toLong()),
            launch =
              SimulatorLaunch(
                sessionId = "",
                mode = mode,
                apks = apks,
                packages =
                  installed
                    .mapNotNull { a -> SimulatorDevice.of(a.device)?.let { it to a.packageName } }
                    .toMap(),
                network = app.config.network,
                launcher = app.config.launcher,
                allowHosts = app.config.allowHosts.toSet(),
                hostApproval = app.config.hostApproval,
                memoryMb = app.config.memoryMb,
                httpProxy = app.config.httpProxy,
                proxyCaPem = app.config.proxyCaPem,
                builtInFirebaseAuth = app.config.builtInFirebaseAuth,
                setups = setups,
                deferred = deferred,
                restoreData = resume.mapNotNull { (d, h) -> h.data?.let { d to it } }.toMap(),
                launchState = fixture.launchState,
                adb = adb,
                backend = engine,
              ),
            fixture = fixture.steps,
            responders = responders,
            version = release?.version ?: installed.firstNotNullOfOrNull { it.version },
            guest = guest,
            keepAs = keepAs,
            usualBackend = isUsual(backend, app.config.backend),
            restores = restores(engine),
          )
          .also {
            for ((device, h) in resume) {
              if (h.activity != null && h.savedState != null) {
                it.restore[device] = h.activity to h.savedState
              }
              it.restoreDisplay[device] = h
            }
            sessions[it.id] = it
            queue.addLast(it)
          }
      }
    replaced.forEach { close(it.id, "replaced by its owner's new session") }
    onLog(
      "serve: simulator session ${session.id}: $appId ${mode.id} (${kind.name.lowercase()}) queued",
    )
    pump()
    return Started.Ok(session)
  }

  /**
   * Starts a session for an ephemeral PR build ([SimulatorBuildRecord]), sharing this pool's boot
   * concurrency, memory budget, idle tiers, and command allowlist.
   */
  fun startBuild(
    build: SimulatorBuildRecord,
    project: SimulatorProjectConfig,
    mode: SimulatorMode,
    apks: Map<SimulatorDevice, File>,
    tier: SimulatorControlPolicy.Tier,
    ownerKey: String?,
    guest: Boolean = false,
    setups: Map<SimulatorDevice, SimulatorDeviceSetup> = emptyMap(),
    deferred: Set<SimulatorDevice> = emptySet(),
    startLink: String? = null,
    /** As [start]'s. */
    backend: String? = null,
  ): Started {
    sweep()
    val appId = "build:${build.buildId}"
    invalidDevices(mode, setups, deferred)?.let {
      return it
    }
    if (build.expired) {
      return Started.Invalid(410, "sim_build_expired", "build ${build.buildId} has expired")
    }
    if (mode.id !in build.modes) {
      return Started.Invalid(
        422,
        "simulator_mode_unavailable",
        "$appId cannot run ${mode.id}: it has ${build.apks.map { it.device }.ifEmpty { listOf("no") }} APK(s)",
      )
    }
    val fixture =
      when (
        val parsed =
          project.fixture?.let { SimulatorFixture.steps(it, mode.devices) }
            ?: SimulatorFixture.Parsed.Ok(emptyList())
      ) {
        is SimulatorFixture.Parsed.Ok -> parsed
        is SimulatorFixture.Parsed.Invalid ->
          return Started.Invalid(422, "simulator_fixture_invalid", parsed.reason)
      }
    val responders =
      when (
        val parsed =
          project.responders?.let { SimulatorResponders.rules(it, mode.devices) }
            ?: SimulatorResponders.Parsed.Ok(emptyList())
      ) {
        is SimulatorResponders.Parsed.Ok ->
          parsed.rules.takeIf { it.isNotEmpty() }?.let { SimulatorResponders.Engine(it, clock) }
        is SimulatorResponders.Parsed.Invalid ->
          return Started.Invalid(422, "simulator_responders_invalid", parsed.reason)
      }
    when (val availability = runtime.availability()) {
      is SimulatorRuntime.Availability.Unavailable ->
        return Started.Unavailable(availability.code, availability.reason)
      SimulatorRuntime.Availability.Ready -> Unit
    }
    val engine =
      backendOf(backend, project.backend, appId, mode, setups) { default ->
        needsSimulator(default, fixture, responders, apks.values)
      }
    refusedBackend(engine, mode, setups)?.let {
      return it
    }
    val needMb = estimateMb(appId, mode, backend = engine)
    if (needMb > capacity.memoryBudgetMb) {
      return Started.Unavailable(
        "simulator_too_large",
        "$appId in ${mode.id} needs about $needMb MB; this server lends the " +
          "simulator ${capacity.memoryBudgetMb} MB",
      )
    }
    val now = clock()
    val deadline =
      minOf(
        now +
          TimeUnit.MINUTES.toMillis(
            project.maxSessionMinutes
              .let { if (guest) minOf(it, capacity.guestSessionMinutes) else it }
              .toLong(),
          ),
        build.expiresAtEpochMillis,
      )
    val replaced = mutableListOf<Session>()
    val session =
      synchronized(this) {
        val open = sessions.values.filter { !it.stage.ended }
        if (ownerKey != null) {
          guestRefusal(open, ownerKey, guest)?.let {
            return Started.Busy(it)
          }
          val theirs = open.filter { it.ownerKey == ownerKey }.sortedBy { it.createdAtMillis }
          replaced += theirs.take((theirs.size - perOwner(guest) + 1).coerceAtLeast(0))
        }
        if (queue.size >= capacity.maxQueued) {
          return Started.Busy("${queue.size} simulator sessions are already waiting on this server")
        }
        Session(
            id = token(16),
            secret = token(32),
            appId = appId,
            mode = mode,
            kind = Kind.PAGE,
            tier = tier,
            ownerKey = ownerKey,
            createdAtMillis = now,
            deadlineMillis = deadline,
            launch =
              SimulatorLaunch(
                sessionId = "",
                mode = mode,
                apks = apks,
                packages =
                  build.apks
                    .mapNotNull { a -> SimulatorDevice.of(a.device)?.let { it to a.packageName } }
                    .toMap(),
                network = project.network,
                launcher = project.launcher,
                allowHosts = project.allowHosts.toSet(),
                builtInFirebaseAuth = project.builtInFirebaseAuth,
                setups = setups,
                deferred = deferred,
                launchState = fixture.launchState,
                backend = engine,
              ),
            fixture = fixture.steps,
            responders = responders,
            version = build.shortSha(),
            guest = guest,
            startLink = startLink,
            usualBackend = isUsual(backend, project.backend),
            restores = restores(engine),
          )
          .also {
            sessions[it.id] = it
            queue.addLast(it)
          }
      }
    replaced.forEach { close(it.id, "replaced by its owner's new session") }
    onLog("serve: simulator session ${session.id}: $appId ${mode.id} (build) queued")
    pump()
    return Started.Ok(session)
  }

  /**
   * Why an app set up like this is the simulator's where no backend was asked for: what [default]
   * would leave out without a word.
   */
  private fun needsSimulator(
    default: String,
    fixture: SimulatorFixture.Parsed.Ok,
    responders: SimulatorResponders.Engine?,
    apks: Collection<File>,
  ): String? {
    val lacks =
      fixture.commands().firstNotNullOfOrNull { (command, arguments) ->
        SimulatorBackends.lacks(default, command, arguments)
      }
    val unanswered = responders?.lacks(default)
    val (faces, others) = apks.partition(SimulatorAppRegistry::hasNoCode)
    val showsFaces = runtime.backends().any { it.id == default && it.formatFaces }
    return when {
      lacks != null -> "its fixture sets $lacks"
      unanswered != null -> "its responders need $unanswered"
      faces.isNotEmpty() && !showsFaces -> "it is a watch face without code"
      others.any(SimulatorAppRegistry::hasNoScreen) -> "it has no activity to start"
      else -> null
    }
  }

  /** Sessions one owner may hold: a guest one. */
  private fun perOwner(guest: Boolean): Int = if (guest) 1 else capacity.maxPerOwner

  /**
   * Why guest [ownerKey] may not start a session now, or null when they may: the guests with an
   * open session are at [Capacity.maxGuestUsers], and they are not one of them (a guest's reload
   * replaces their own session). Called holding `this`.
   */
  private fun guestRefusal(open: List<Session>, ownerKey: String, guest: Boolean): String? {
    if (!guest) return null
    if (capacity.maxGuestUsers <= 0) return "this server admits no guests now"
    val guests = open.filter { it.guest }.mapNotNull { it.ownerKey }.toSet()
    if (ownerKey in guests || guests.size < capacity.maxGuestUsers) return null
    return "the simulator is open to ${capacity.maxGuestUsers} guests at a time, and all are " +
      "using it; try again in a few minutes"
  }

  /** Guests with an open session now. */
  fun activeGuests(): Int =
    sessions.values.filter { it.guest && !it.stage.ended }.mapNotNull { it.ownerKey }.toSet().size

  /** Ends every guest session: the operator switched guests off. */
  fun closeGuests(reason: String) {
    sessions.values.filter { it.guest && !it.stage.ended }.forEach { close(it.id, reason) }
  }

  /**
   * Closes every open session running [appId] (for example when a PR build expires or is deleted).
   */
  fun closeByAppId(appId: String, reason: String) {
    sessions.values.filter { it.appId == appId && !it.stage.ended }.forEach { close(it.id, reason) }
  }

  /** Where [session] is in the queue (0 = next), or null when it is not waiting. */
  /** The time sessions are kept by: a status, its progress and time left read it, not the wall. */
  internal fun now(): Long = clock()

  fun queuePosition(session: Session): Int? =
    synchronized(this) { queue.indexOf(session).takeIf { it >= 0 } }

  /**
   * Admit queued sessions, oldest first, while a boot slot and the memory are free, hibernating
   * paused sessions nobody is looking at when that frees enough. Head-of-line: a large session at
   * the front waits for room rather than being overtaken for ever.
   */
  /** Boot slots in use: sessions booting, and devices started later that are booting. */
  private fun bootsInUse(running: Collection<Session>): Int =
    running.count { it.stage.booting } + running.sumOf { it.bootingDevices.size }

  /**
   * Wait for a boot slot for [device] of [session], then take it. A session waiting in the queue
   * does not hold one back: it may be waiting on memory, which a running session's device has.
   */
  private fun awaitBootSlot(session: Session, device: SimulatorDevice, deadline: Long) {
    while (true) {
      synchronized(this) {
        val running = sessions.values.filter { it.stage.holdsMemory }
        if (bootsInUse(running) < capacity.maxConcurrentBoots) {
          session.bootingDevices += device
          return
        }
      }
      if (session.stage.ended) error("the session ended")
      check(clock() <= deadline) {
        "${device.id} waited ${bootTimeoutMillis / 1000}s for a free boot slot"
      }
      Thread.sleep(BOOT_POLL_MILLIS)
    }
  }

  private fun pump() {
    val admitted = mutableListOf<Session>()
    val reclaim = mutableListOf<Session>()
    val evict = mutableListOf<Session>()
    synchronized(this) {
      while (queue.isNotEmpty()) {
        if (queue.first().stage.ended || !isOpen(queue.first())) {
          queue.removeFirst()
          continue
        }
        // Members are served before waiting guests: a member queued behind a guest does not wait
        // on it, and can end running guests' sessions for room the guest at the head could not.
        val next = queue.firstOrNull { !it.guest && !it.stage.ended && isOpen(it) } ?: queue.first()
        // A session admitted earlier in this pass is already STARTING, so it is counted here and
        // only here: `admitted` is not added again.
        val running =
          sessions.values.filter { it.stage.holdsMemory && it !in reclaim } + savings.keys
        if (bootsInUse(running) >= capacity.maxConcurrentBoots) break
        val need =
          maxOf(estimateMb(next.appId, next.mode, next.adb, next.backend), next.launch.reservedMb)
        var used = running.sumOf(::chargeMb)
        var count = running.size
        if (count >= capacity.maxSessions || used + need > capacity.memoryBudgetMb) {
          // Room can be made from paused sessions with no visible viewer, least recently used
          // first.
          val candidates =
            running
              .filter { it.stage == SimulatorStage.PAUSED && it.visibleSockets.get() == 0 }
              .sortedBy { it.lastInputMillis }
          val freed = mutableListOf<Session>()
          for (c in candidates) {
            if (count < capacity.maxSessions && used + need <= capacity.memoryBudgetMb) break
            freed += c
            used -= chargeMb(c)
            count--
          }
          // Still short for a member's session: guests' sessions give way, the oldest first.
          if (
            !next.guest && (count >= capacity.maxSessions || used + need > capacity.memoryBudgetMb)
          ) {
            val guests = running.filter { it.guest && it !in freed }.sortedBy { it.createdAtMillis }
            val ended = mutableListOf<Session>()
            for (g in guests) {
              if (count < capacity.maxSessions && used + need <= capacity.memoryBudgetMb) break
              ended += g
              used -= chargeMb(g)
              count--
            }
            if (count < capacity.maxSessions && used + need <= capacity.memoryBudgetMb) {
              evict += ended
              reclaim += freed
              break
            }
          }
          if (count >= capacity.maxSessions || used + need > capacity.memoryBudgetMb) break
          // Make the room first and admit on the next pass, from what was really freed: a
          // candidate a viewer woke meanwhile is not hibernated, and its memory is not counted.
          reclaim += freed
          break
        }
        queue.remove(next)
        next.stage = SimulatorStage.STARTING
        next.stageAtMillis = clock()
        next.timeline.expected = timings.expected(next.appId, next.mode, next.resuming)
        next.timeline.enter(SimulatorBootPhase.STARTING, next.stageAtMillis)
        admitted += next
      }
    }
    admitted.forEach { s -> starter.execute { boot(s) } }
    // close() pumps again, from what was really freed.
    evict.forEach {
      close(it.id, "ended to make room for a member's session (guest sessions give way)")
    }
    if (reclaim.isNotEmpty() && reclaim.count(::hibernate) > 0) pump()
  }

  private fun boot(session: Session) {
    val process =
      try {
        // A wake from hibernation starts the devices that were running; one still waiting waits.
        runtime.start(
          keptLaunch(session)
            .copy(
              sessionId = session.id,
              deferred = session.waiting.toSet(),
              setups = session.launch.setups + session.setupOverrides,
            ),
        ) { device, event ->
          onEvent(session, device, event)
        }
      } catch (e: Exception) {
        fail(session, "simulator_start_failed", "the simulator could not start", listOf("$e"))
        return
      }
    session.process = process
    if (!isOpen(session)) {
      runCatching { process.close() }
      pump()
      return
    }
    try {
      val deadline = clock() + bootTimeoutMillis
      while (session.ready.size < session.devices.size) {
        if (session.stage.ended) return
        if (!process.alive) {
          failExited(session, process, booting = true)
          return
        }
        if (clock() > deadline) {
          fail(
            session,
            "simulator_boot_timeout",
            "the app did not reach its first frame in ${bootTimeoutMillis / 1000}s",
            process.stderrTail(),
          )
          return
        }
        session.readyLock.lock()
        try {
          if (session.ready.size < session.devices.size && !session.stage.ended) {
            session.readySignal.await(BOOT_POLL_MILLIS, TimeUnit.MILLISECONDS)
          }
        } finally {
          session.readyLock.unlock()
        }
      }
      val postReadyChanged =
        session.fixture.any { it.device in session.devices } ||
          session.restoreDisplay.isNotEmpty() ||
          session.restore.isNotEmpty() ||
          (!session.resuming && session.startLink != null)
      // The test devices and data before anything else: the app's restored screen, and the first
      // viewer, find the device already set up.
      applyFixture(session, process)?.let { problem ->
        fail(session, "simulator_fixture_failed", problem, process.stderrTail())
        return
      }
      restoreState(session)
      if (!session.resuming) openStartLink(session, process)
      for (device in session.devices) {
        if (postReadyChanged || session.displays[device] == null) {
          runCatching { learnDisplay(session, device) }
        }
      }
      if (!session.stage.ended) {
        // Everything going live sets is stamped with one time, and the stage is published last:
        // whoever sees LIVE (a sweep, a viewer, a test's clock) sees its times too, not a moment
        // where they still hold the boot's.
        val at = clock()
        session.stageAtMillis = at
        finishLaunch(session, "live")
        session.lastInputMillis = at
        session.lastActivityMillis = at
        if (session.firstLiveAtMillis == null && !session.resuming) {
          session.firstLiveAtMillis = at
        }
        // Hidden-time counts from going live, not from the request: a boot is not idleness.
        if (session.visibleSockets.get() == 0) session.hiddenSinceMillis = at
        session.resuming = false
        if (!session.stage.ended) session.stage = SimulatorStage.LIVE
      }
    } finally {
      if (session.stage.ended) runCatching { process.close() }
      pump()
    }
  }

  /**
   * [session]'s launch with the app data its account kept, once any earlier session of theirs has
   * finished leaving it; the launch as it is for one that keeps none. A session woken from
   * hibernation starts on what it kept as it went to sleep.
   */
  private fun keptLaunch(session: Session): SimulatorLaunch {
    val account = session.keepAs
    if (kept == null || account == null || !session.keeping) return session.launch
    // start() closes these too, but this session may be admitted before it gets there.
    sessions.values
      .filter { it.order < session.order && it.keeps(account, session.appId) }
      .forEach { close(it.id, "replaced by its owner's new session") }
    for ((other, saved) in savings) {
      if (other !== session && other.keeps(account, session.appId)) {
        runCatching { saved.get(KEEP_WAIT_MILLIS, TimeUnit.MILLISECONDS) }
      }
    }
    val first = !session.resuming
    // Handed over from the desktop with data of its own: that is what is kept from here on.
    if (first && session.launch.restoreData.isNotEmpty()) {
      session.kept = SimulatorKeptStateV1(SimulatorKeptStateV1.NEW)
      return session.launch
    }
    val builds = session.launch.apks.keys.mapNotNull { d -> session.build(d)?.let { d to it } }
    val opened =
      try {
        kept.open(account, session.appId, builds.toMap())
      } catch (e: Exception) {
        onLog("serve: simulator ${session.id}: kept data: $e")
        stopKeeping(session, SimulatorKeptStateV1.FAILED, "the app data kept could not be read")
        return session.launch
      }
    return when (opened) {
      SimulatorKeptData.Opened.Empty -> {
        if (first) session.kept = SimulatorKeptStateV1(SimulatorKeptStateV1.NEW)
        session.launch
      }
      SimulatorKeptData.Opened.Refused -> {
        stopKeeping(
          session,
          SimulatorKeptStateV1.REFUSED,
          "the app data kept is from a build signed with another key, so this session started " +
            "without it and will not replace it",
        )
        session.launch
      }
      is SimulatorKeptData.Opened.Data -> {
        if (opened.zips.values.any { !readable(AppDataArchive.layoutOf(it), session.backend) }) {
          stopKeeping(
            session,
            SimulatorKeptStateV1.REFUSED,
            "the app data kept was saved on another engine, whose data this one cannot read, so " +
              "this session started without it and will not replace it",
          )
          return session.launch
        }
        if (first) {
          session.kept = SimulatorKeptStateV1(SimulatorKeptStateV1.RESTORED, opened.savedAtMillis)
        }
        session.launch.copy(restoreData = opened.zips)
      }
    }
  }

  private fun stopKeeping(session: Session, state: String, reason: String? = null) {
    session.keeping = false
    session.kept = SimulatorKeptStateV1(state, reason = reason)
  }

  /**
   * Keeps [session]'s app data ([SimulatorKeptData]), read from its running [process]. Returns why
   * it was not kept, for whoever is looking, or null; what was kept before then stays.
   */
  private fun keepData(session: Session, process: SimulatorProcess): String? {
    val account = session.keepAs ?: return null
    if (kept == null || !session.keeping) return session.kept?.reason ?: FORGOTTEN
    return try {
      val data =
        session.devices.associateWith { device ->
          val answer =
            process.command(device, command("exportData"), KEEP_TIMEOUT_MILLIS) as? JsonObject
          val zip =
            (answer?.get("zip") as? JsonPrimitive)?.contentOrNull
              ?: throw SimulatorCommandException("${device.id} gave no app data")
          checkNotNull(session.build(device)) to Base64.getDecoder().decode(zip)
        }
      if (!kept.save(account, session.appId, data) { session.keeping }) return FORGOTTEN
      if (session.kept?.state == SimulatorKeptStateV1.FAILED) {
        session.kept = SimulatorKeptStateV1(SimulatorKeptStateV1.NEW)
      }
      null
    } catch (e: Exception) {
      onLog("serve: simulator ${session.id}: could not keep its app data: $e")
      val why =
        if (e is SimulatorCommandException)
          (SimulatorControlPolicy.redact(JsonPrimitive(e.message ?: "$e"), runtime.hostRoots())
              as JsonPrimitive)
            .content
        else if (e is SimulatorKeptData.TooLargeException) e.message else "it could not be stored"
      "the app data was not kept: $why"
        .also {
          session.kept = SimulatorKeptStateV1(SimulatorKeptStateV1.FAILED, reason = it)
        }
    }
  }

  private fun Session.keeps(account: String, app: String) =
    keeping && keepAs == account && appId == app

  private fun Session.build(device: SimulatorDevice): SimulatorKeptData.Build? {
    val apk = launch.apks[device] ?: return null
    val pkg = launch.packages[device] ?: return null
    return SimulatorKeptData.Build(pkg, apk)
  }

  /** Whether this server keeps app data between sessions. */
  val keepsData: Boolean
    get() = kept != null

  /** What [account] has kept. */
  fun keptData(account: String): List<SimulatorKeptAppV1> = kept?.list(account).orEmpty()

  /**
   * Deletes what [account] kept of [appId], and has a session of theirs that is running or still
   * leaving its data keep none. False when there was nothing.
   */
  fun forgetData(account: String, appId: String): Boolean {
    (sessions.values + savings.keys)
      .filter { it.keeps(account, appId) }
      .forEach { stopKeeping(it, SimulatorKeptStateV1.FORGOTTEN) }
    return kept?.forget(account, appId) == true
  }

  /**
   * Runs [session]'s fixture steps in order; the first that fails stops it, and its reason (the
   * simulator's own, redacted) is returned, as `--state` stops a launch on a failing command.
   */
  private fun applyFixture(
    session: Session,
    process: SimulatorProcess,
    devices: Collection<SimulatorDevice> = session.devices,
  ): String? {
    for (step in session.fixture) {
      if (step.device !in devices) continue
      // Set up as far as the app's backend can be: running the app is what it is for.
      if (!session.answers(step.device, step.decision.cmd)) {
        onLog("serve: simulator ${session.id}: ${session.backend} has no ${step.decision.cmd}")
        continue
      }
      if (session.stage.ended) return null
      val failure =
        runCatching {
          process.command(step.device, step.decision.command, COMMAND_TIMEOUT_MILLIS)
        }
          .exceptionOrNull() ?: continue
      val reason =
        SimulatorControlPolicy.redact(
            JsonPrimitive(failure.message ?: "$failure"),
            runtime.hostRoots(),
          )
          .let { (it as JsonPrimitive).content }
      return "the app's fixture failed at \"${step.decision.cmd}\" on ${step.device.id}: $reason"
    }
    return null
  }

  /**
   * A first boot's [Session.startLink]: opened on the phone (or a watch-only build's watch) as a
   * view of that link, limited to the app's own package, so it lands on the screen the PR named.
   * One the app does not handle is logged and leaves the app where it started.
   */
  private fun openStartLink(session: Session, process: SimulatorProcess) {
    val link = session.startLink ?: return
    val device =
      SimulatorDevice.entries.firstOrNull {
        it in session.devices && session.launch.packages[it] != null
      } ?: return
    val pkg = session.launch.packages.getValue(device)
    runCatching {
      process.command(
        device,
        JsonObject(
          mapOf(
            "cmd" to JsonPrimitive("startActivity"),
            "intent" to
              JsonObject(
                mapOf(
                  "action" to JsonPrimitive("android.intent.action.VIEW"),
                  "data" to JsonPrimitive(link),
                  "package" to JsonPrimitive(pkg),
                ),
              ),
          ),
        ),
        COMMAND_TIMEOUT_MILLIS,
      )
    }
      .onSuccess { onLog("serve: simulator ${session.id}: opened $link on ${device.id}") }
      .onFailure { onLog("serve: simulator ${session.id}: could not open $link: $it") }
  }

  /** A woken hibernated session: each device's top activity, recreated from what it saved. */
  private fun restoreState(session: Session) {
    val process = session.process ?: return
    for ((device, h) in session.restoreDisplay) {
      val commands = buildList {
        h.night?.let {
          add(command("uimode") + ("night" to JsonPrimitive(if (it) "yes" else "no")))
        }
        h.fontScale?.let { add(command("fontScale") + ("value" to JsonPrimitive(it))) }
      }
      for (c in commands) {
        runCatching { process.command(device, JsonObject(c), COMMAND_TIMEOUT_MILLIS) }
          .onFailure {
            onLog("serve: simulator ${session.id}: could not restore ${device.id}: $it")
          }
      }
    }
    session.restoreDisplay.clear()
    for ((device, saved) in session.restore) {
      val (activity, state) = saved
      val pkg = session.launch.packages[device] ?: continue
      runCatching {
        process.command(
          device,
          JsonObject(
            mapOf(
              "cmd" to JsonPrimitive("startActivity"),
              "forceStop" to JsonPrimitive(true),
              "intent" to JsonObject(mapOf("component" to JsonPrimitive("$pkg/$activity"))),
              "savedState" to JsonPrimitive(state),
            ),
          ),
          COMMAND_TIMEOUT_MILLIS,
        )
      }
        .onFailure { onLog("serve: simulator ${session.id}: could not restore ${device.id}: $it") }
    }
    session.restore.clear()
  }

  private fun learnDisplay(session: Session, device: SimulatorDevice) {
    val info = session.process?.command(device, command("info"), INFO_TIMEOUT_MILLIS) as? JsonObject
    if (applyDisplayInfo(session, device, info)) return
    val round =
      (info?.get("round") as? JsonPrimitive)?.booleanOrNull ?: (device == SimulatorDevice.WATCH)
    val frame = frame(session, device, force = true) ?: return
    session.displays[device] = Display(frame.widthPx, frame.heightPx, round)
  }

  private fun applyDisplayInfo(
    session: Session,
    device: SimulatorDevice,
    info: JsonObject?,
  ): Boolean {
    if (info == null) return false
    val listed =
      (info["displays"] as? kotlinx.serialization.json.JsonArray)
        ?.mapNotNull { it as? JsonObject }
        ?.mapNotNull { d ->
          val id = (d["id"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
          val w = (d["width"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
          val h = (d["height"] as? JsonPrimitive)?.intOrNull ?: return@mapNotNull null
          ShownDisplay(id, (d["name"] as? JsonPrimitive)?.contentOrNull ?: "Display $id", w, h)
        }
        .orEmpty()
        .sortedBy { it.id }
    if (listed.size > 1) session.displayLists[device] = listed
    else session.displayLists.remove(device)
    val shown = session.viewDisplay[device]?.let { id -> listed.firstOrNull { it.id == id } }
    if (shown != null) {
      session.displays[device] = Display(shown.widthPx, shown.heightPx, false)
      return true
    }
    session.viewDisplay.remove(device)
    val round =
      (info["round"] as? JsonPrimitive)?.booleanOrNull ?: (device == SimulatorDevice.WATCH)
    val width = (info["width"] as? JsonPrimitive)?.intOrNull
    val height = (info["height"] as? JsonPrimitive)?.intOrNull
    if (width != null && height != null) {
      session.displays[device] = Display(width, height, round)
      return true
    }
    return false
  }

  private fun onEvent(session: Session, device: SimulatorDevice, event: JsonObject) {
    when ((event["event"] as? JsonPrimitive)?.contentOrNull) {
      "conversion" -> {
        if (session.stage == SimulatorStage.STARTING) setStage(session, SimulatorStage.CONVERTING)
        session.timeline.enter(SimulatorBootPhase.CONVERTING, clock())
      }
      "startup" ->
        SimulatorBootPhase.ofStartupMark((event["phase"] as? JsonPrimitive)?.contentOrNull)?.let {
          session.timeline.reach(device, it, session.devices, clock())
        }
      "ready" -> {
        if (session.stage.booting) setStage(session, SimulatorStage.BOOTING)
        SimulatorCapabilities.of(event)?.let { session.capabilities[device] = it }
        applyDisplayInfo(session, device, event)
        session.ready += device
        (event["startup"] as? JsonObject)?.let { startup ->
          session.timeline.childStartup(device, startup)
          // It started without the data, or with part of it: what is kept must not become that.
          if (session.keeping && (startup["restoreError"] as? JsonPrimitive)?.contentOrNull != null)
            stopKeeping(
              session,
              SimulatorKeptStateV1.FAILED,
              "the app data kept could not be put back; it is left as it was",
            )
        }
        session.timeline.reach(device, SimulatorBootPhase.SETUP, session.devices, clock())
        session.readyLock.lock()
        try {
          session.readySignal.signalAll()
        } finally {
          session.readyLock.unlock()
        }
      }
    }
    session.responders?.let { engine ->
      for (firing in engine.onEvent(device, event)) {
        // Off the event thread, after its delay, then in order with the session's other firings.
        runCatching {
          responder.schedule(
            {
              session.responses += firing
              drainResponses(session)
            },
            firing.delayMs,
            TimeUnit.MILLISECONDS,
          )
        }
      }
    }
    answerGenAi(session, device, event)
    session.listeners.forEach { runCatching { it(device, event) } }
  }

  /**
   * Has [sharedModel] answer a prompt the app's own fixture left (a `genai` `request` event), a
   * piece at a time. In flight throughout, so the session is not paused or hibernated under it.
   */
  private fun answerGenAi(session: Session, device: SimulatorDevice, event: JsonObject) {
    val model = sharedModel ?: return
    if ((event["event"] as? JsonPrimitive)?.contentOrNull != "genai") return
    val promptId = (event["promptId"] as? JsonPrimitive)?.intOrNull ?: return
    val op = (event["op"] as? JsonPrimitive)?.contentOrNull
    val prompt = device to promptId
    if (op == "cancelled") session.prompts.remove(prompt)
    if (op != "request") return
    val request = event["request"] as? JsonObject ?: return
    session.prompts += prompt
    runCatching {
      starter.execute {
        // An app may ask while it boots (fixture, restored screens), when nothing pauses it.
        val process =
          enter(session)
            ?: synchronized(session) {
              session.process
                ?.takeIf { session.stage.booting && it.alive }
                ?.also { session.inFlight.incrementAndGet() }
            }
        if (process == null) {
          session.prompts -= prompt
          return@execute
        }
        fun waiting() = !session.stage.ended && prompt in session.prompts
        fun respond(answer: JsonObject) {
          check(waiting()) { "the app stopped waiting" }
          process.command(
            device,
            buildJsonObject {
              put("cmd", "genai")
              put("op", "respond")
              put("promptId", promptId)
              answer.forEach { (key, value) -> put(key, value) }
            },
            RESPONSE_TIMEOUT_MILLIS,
          )
        }
        try {
          val rest =
            model.answer(request, ::waiting) { respond(buildJsonObject { put("delta", it) }) }
          respond(rest)
        } catch (e: Exception) {
          onLog("serve: simulator ${session.id}: genai prompt $promptId failed: ${e.message}")
          // Nothing of the model's server reaches the app but that it failed.
          runCatching { respond(buildJsonObject { put("error", "BUSY") }) }
        } finally {
          session.prompts -= prompt
          session.inFlight.decrementAndGet()
          session.lastActivityMillis = clock()
        }
      }
    }
      .onFailure { session.prompts -= prompt }
  }

  /**
   * Sends [session]'s due responder firings, one at a time and in order. A failed send is logged
   * and the rest go on: a test device that misses one answer is still the device the app expects.
   */
  private fun drainResponses(session: Session) {
    if (!session.draining.compareAndSet(false, true)) return
    runCatching {
      starter.execute {
        try {
          while (true) {
            val firing = session.responses.poll() ?: break
            // As a command: in flight, so the session is not paused or hibernated under it. While
            // it boots (fixture, restored screens) its process runs and nothing pauses it, so it is
            // answered then too. A session paused or ended (its app frozen or gone) hears nothing,
            // as from a device that went out of reach.
            val entered = enter(session)
            val process =
              entered ?: session.process?.takeIf { session.stage.booting && it.alive } ?: continue
            try {
              for (decision in firing.decisions) {
                runCatching {
                  process.command(firing.device, decision.command, RESPONSE_TIMEOUT_MILLIS)
                }
                  .onFailure {
                    onLog(
                      "serve: simulator ${session.id}: responder ${firing.rule} " +
                        "\"${decision.cmd}\" on ${firing.device.id} failed: ${it.message}",
                    )
                  }
              }
            } finally {
              if (entered != null) session.inFlight.decrementAndGet()
              session.lastActivityMillis = clock()
            }
          }
        } finally {
          session.draining.set(false)
          // A firing queued while this one was finishing.
          if (session.responses.isNotEmpty()) drainResponses(session)
        }
      }
    }
      .onFailure { session.draining.set(false) }
  }

  /**
   * [session]'s launch ended ([outcome]: `live`, `failed`, `closed`): logged as a line an operator
   * can read and as a record the timings keep and learn from. Only the first end of a launch
   * counts.
   */
  private val recentLaunchHistory = ArrayDeque<SimulatorRecentLaunchV1>()

  /** Up to 10 most recent completed launches (anonymized, newest first) for `/status`. */
  internal fun recentLaunches(): List<SimulatorRecentLaunchV1> =
    synchronized(recentLaunchHistory) { recentLaunchHistory.toList() }

  private fun recordRecentLaunch(summary: SimulatorRecentLaunchV1) {
    synchronized(recentLaunchHistory) {
      recentLaunchHistory.addFirst(summary)
      while (recentLaunchHistory.size > 10) recentLaunchHistory.removeLast()
    }
  }

  private fun stderrHint(process: SimulatorProcess): String? =
    stderrHint(runCatching { process.stderrTail() }.getOrNull().orEmpty())

  internal fun stderrHint(rawLines: List<String>): String? {
    val lines = rawLines.filter { it.isNotBlank() }
    val nonSummary = lines.filterNot {
      "  [app] " in it ||
        "  [simulator] " in it ||
        "android-simulator: errors this run:" in it ||
        "android-simulator: dex-translator:" in it
    }
    val uncaughtIdx = nonSummary.indexOfLast { "Uncaught exception" in it }
    val raw =
      if (uncaughtIdx >= 0 && uncaughtIdx + 1 < nonSummary.size) {
        "${nonSummary[uncaughtIdx].trim()} ${nonSummary[uncaughtIdx + 1].trim()}"
      } else {
        nonSummary.lastOrNull {
          "Caused by:" in it || "Exception" in it || "Error" in it || "FATAL" in it
        }
          ?: lines.lastOrNull {
            "Caused by:" in it || "Exception" in it || "Error" in it || "FATAL" in it
          }
          ?: nonSummary.lastOrNull()
          ?: lines.lastOrNull()
          ?: return null
      }
    return (SimulatorControlPolicy.redact(JsonPrimitive(raw.trim()), runtime.hostRoots())
        as JsonPrimitive)
      .content
  }

  private fun finishLaunch(session: Session, outcome: String, code: String? = null) {
    val timeline = session.timeline
    val now = clock()
    val last = timeline.phase()
    if (!timeline.finish(outcome, now)) return
    val phases = timeline.phases(now)
    val childStartup = timeline.childStartup()
    val record =
      SimulatorLaunchRecordV1(
        sessionId = session.id,
        appId = session.appId,
        mode = session.mode.id,
        version = session.version,
        devices = session.devices.map { it.id },
        wake = timeline.wake,
        guest = session.guest,
        outcome = outcome,
        code = code,
        startedAtEpochMillis = timeline.startedAtMillis,
        totalMillis = now - timeline.startedAtMillis,
        lastPhase = last.id,
        phases = phases,
        childStartup = childStartup,
      )
    // What the simulator's launches take, which another backend's would mislead.
    if (session.backend == null)
      runCatching { timings.record(record) }.onFailure { onLog("serve: launch timing: $it") }
    val primary = childStartup.values.firstOrNull()
    val dex = primary?.get("dex") as? JsonObject
    val phaseMs = phases.associate { it.phase to it.durationMillis }
    val summary =
      SimulatorRecentLaunchV1(
        mode = session.mode.id,
        outcome = outcome,
        totalMs = record.totalMillis,
        pooled = (primary?.get("pooled") as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull(),
        dexTranslator = (primary?.get("dexTranslator") as? JsonPrimitive)?.contentOrNull,
        singleShadowMap =
          (primary?.get("singleShadowMap") as? JsonPrimitive)
            ?.contentOrNull
            ?.toBooleanStrictOrNull(),
        aotCache =
          (primary?.get("aotCache") as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull(),
        flatFramework =
          (primary?.get("flatFramework") as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull(),
        queuedMs = phaseMs[SimulatorBootPhase.QUEUED.id]?.takeIf { it > 0 },
        startingMs = phaseMs[SimulatorBootPhase.STARTING.id],
        convertingMs = phaseMs[SimulatorBootPhase.CONVERTING.id],
        bindWaitMs = (primary?.get("bindWaitMs") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
        sandboxMs = (primary?.get("sandboxMs") as? JsonPrimitive)?.longOrNull,
        applicationMs = (primary?.get("applicationMs") as? JsonPrimitive)?.longOrNull,
        firstActivityMs = (primary?.get("firstActivityMs") as? JsonPrimitive)?.longOrNull,
        setupMs = phaseMs[SimulatorBootPhase.SETUP.id],
        dexInitMs = (dex?.get("dexInitMs") as? JsonPrimitive)?.longOrNull,
        dexDiskHits = (dex?.get("diskCacheHits") as? JsonPrimitive)?.intOrNull,
        dexTranslated = (dex?.get("translatedClasses") as? JsonPrimitive)?.intOrNull,
        dexTranslateMs = (dex?.get("translateMs") as? JsonPrimitive)?.longOrNull,
        error =
          if (outcome == "live") null
          else
            (session.failureReason ?: code)?.let { raw ->
              (SimulatorControlPolicy.redact(JsonPrimitive(raw), runtime.hostRoots())
                  as JsonPrimitive)
                .content
                .take(200)
            },
      )
    recordRecentLaunch(summary)
    val breakdown =
      phases
        .filter { it.durationMillis != null }
        .joinToString(", ") { "${it.phase} ${"%.1f".format(it.durationMillis!! / 1000.0)}s" }
    val pathInfo = buildList {
      summary.pooled?.let { add(if (it) "pooled" else "cold") }
      summary.dexTranslator?.let { add("dex=$it") }
      if (summary.aotCache == true) add("aot")
      if (summary.flatFramework == true) add("flat")
      if (summary.dexDiskHits != null || summary.dexTranslated != null) {
        add("hits=${summary.dexDiskHits ?: 0}/trans=${summary.dexTranslated ?: 0}")
      }
    }
      .joinToString(" ")
      .let { if (it.isEmpty()) "" else " [$it]" }
    onLog(
      "serve: simulator ${session.id}: ${session.appId}/${session.mode.id} " +
        (if (timeline.wake) "wake " else "launch ") +
        "$outcome${code?.let { " ($it)" }.orEmpty()} in " +
        "${"%.1f".format(record.totalMillis / 1000.0)}s$pathInfo: $breakdown",
    )
  }

  private fun setStage(session: Session, stage: SimulatorStage) {
    if (session.stage.ended) return
    session.stage = stage
    session.stageAtMillis = clock()
  }

  /**
   * [session]'s simulator ended on its own: say how ([SimulatorProcess.death]), so a viewer sees
   * "ran out of memory" or "crashed in native code" rather than only that it exited, and an
   * operator sees the exit status and the memory it last measured above its stderr.
   */
  private fun failExited(session: Session, process: SimulatorProcess, booting: Boolean = false) {
    val death = runCatching { process.death() }.getOrNull()
    val rss = session.rssMb
    val reason =
      when {
        death == null && booting -> "the simulator exited before the app's first frame"
        death == null -> "the simulator exited"
        else ->
          death.reason.removeSuffix(".") +
            listOfNotNull(
                rss?.takeIf { death.outOfMemory }?.let { "last measured at $it MB" },
                "before the app's first frame".takeIf { booting },
              )
              .joinToString("") { " ($it)" } +
            "."
      }
    val code =
      when {
        death?.outOfMemory == true -> "simulator_out_of_memory"
        death?.signal != null -> "simulator_killed"
        else -> "simulator_exited"
      }
    val header =
      listOfNotNull(
        death?.let {
          "simulator ended: exit ${it.exitCode}" +
            (it.signal?.let { s -> " ($s)" } ?: "") +
            (if (it.outOfMemory) ", out of memory" else "")
        },
        rss?.let { "last measured memory: $it MB (sampled every ${sweepMillis / 1000} s)" },
      )
    fail(session, code, reason, header + process.stderrTail())
  }

  private fun fail(session: Session, code: String, reason: String, diagnostics: List<String>) {
    if (session.stage.ended) return
    session.failureCode = code
    session.failureReason = reason
    session.diagnostics = condenseDiagnostics(diagnostics, MAX_DIAGNOSTICS)
    setStage(session, SimulatorStage.FAILED)
    finishLaunch(session, "failed", code)
    onLog("serve: simulator session ${session.id} failed: $code $reason")
    runCatching { session.process?.close() }
    egressGrants?.let { runCatching { it.end(session.id) } }
    pump()
  }

  /**
   * Start [device], which [session]'s launch deferred: its JVM joins the running session (paired
   * with the devices already there), gets the app's fixture steps for it, and comes on screen;
   * viewers are sent a new lane. Returns at once; [Session.deviceStates] follows it. Null when it
   * is starting (or already was); otherwise why it cannot.
   */
  fun startDevice(
    session: Session,
    device: SimulatorDevice,
    /** Its display and API level, in place of what the launch named; null keeps that. */
    setup: SimulatorDeviceSetup? = null,
  ): String? {
    if (device !in session.mode.devices) return "this session has no ${device.id}"
    if (device !in session.waiting) return null
    setup?.let {
      invalidDevices(session.mode, mapOf(device to it), emptySet())?.let { invalid ->
        return invalid.reason
      }
      val refused = refusedBackend(session.backend, session.mode, mapOf(device to it))
      if (refused is Started.Invalid) return refused.reason
    }
    if (!wake(session)) {
      return if (session.stage == SimulatorStage.QUEUED || session.stage.booting)
        "the session is starting; try again once it is live"
      else "the session is ${session.stage.id}, not live"
    }
    val process = enter(session) ?: return "the session is ${session.stage.id}, not live"
    synchronized(session) {
      if (!session.waiting.remove(device)) {
        session.inFlight.decrementAndGet()
        return null
      }
      session.startingDevices += device
      session.deviceFailures.remove(device)
      setup?.let { session.setupOverrides[device] = it }
    }
    onLog("serve: simulator session ${session.id}: starting ${device.id}")
    // In flight until it is up: the session is not paused or hibernated under a boot.
    val deviceStartAt = clock()
    starter.execute {
      try {
        // A device that reached its first frame on an earlier try (and failed after, in its
        // fixture) is still running: its readiness stands, and this try runs the fixture again.
        if (device !in session.ready) {
          awaitBootSlot(session, device, clock() + bootTimeoutMillis)
          process.startDevice(device, setup)
        }
        val deadline = clock() + bootTimeoutMillis
        while (device !in session.ready) {
          if (session.stage.ended) return@execute
          check(process.alive) { "the simulator exited before ${device.id}'s first frame" }
          check(clock() <= deadline) {
            "${device.id} did not reach its first frame in ${bootTimeoutMillis / 1000}s"
          }
          session.readyLock.lock()
          try {
            if (device !in session.ready && !session.stage.ended) {
              session.readySignal.await(BOOT_POLL_MILLIS, TimeUnit.MILLISECONDS)
            }
          } finally {
            session.readyLock.unlock()
          }
        }
        releaseBootSlot(session, device)
        val setupStartAt = clock()
        val hasDeviceFixture = session.fixture.any { it.device == device }
        applyFixture(session, process, listOf(device))?.let { error(it) }
        if (hasDeviceFixture || session.displays[device] == null) {
          runCatching { learnDisplay(session, device) }
        }
        val setupMs = (clock() - setupStartAt).coerceAtLeast(0)
        val startup = session.timeline.childStartup()[device.id]
        val dex = startup?.get("dex") as? JsonObject
        recordRecentLaunch(
          SimulatorRecentLaunchV1(
            mode = "${session.mode.id}:${device.id}",
            outcome = "live",
            totalMs = (clock() - deviceStartAt).coerceAtLeast(0),
            pooled =
              (startup?.get("pooled") as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull(),
            dexTranslator = (startup?.get("dexTranslator") as? JsonPrimitive)?.contentOrNull,
            singleShadowMap =
              (startup?.get("singleShadowMap") as? JsonPrimitive)
                ?.contentOrNull
                ?.toBooleanStrictOrNull(),
            aotCache =
              (startup?.get("aotCache") as? JsonPrimitive)?.contentOrNull?.toBooleanStrictOrNull(),
            flatFramework =
              (startup?.get("flatFramework") as? JsonPrimitive)
                ?.contentOrNull
                ?.toBooleanStrictOrNull(),
            bindWaitMs =
              (startup?.get("bindWaitMs") as? JsonPrimitive)?.longOrNull?.takeIf { it > 0 },
            sandboxMs = (startup?.get("sandboxMs") as? JsonPrimitive)?.longOrNull,
            applicationMs = (startup?.get("applicationMs") as? JsonPrimitive)?.longOrNull,
            firstActivityMs = (startup?.get("firstActivityMs") as? JsonPrimitive)?.longOrNull,
            setupMs = setupMs,
            dexInitMs = (dex?.get("dexInitMs") as? JsonPrimitive)?.longOrNull,
            dexDiskHits = (dex?.get("diskCacheHits") as? JsonPrimitive)?.intOrNull,
            dexTranslated = (dex?.get("translatedClasses") as? JsonPrimitive)?.intOrNull,
            dexTranslateMs = (dex?.get("translateMs") as? JsonPrimitive)?.longOrNull,
          ),
        )
        session.startingDevices -= device
        session.laneVersion.incrementAndGet()
        session.lastInputMillis = clock()
      } catch (e: Exception) {
        val reason =
          SimulatorControlPolicy.redact(JsonPrimitive(e.message ?: "$e"), runtime.hostRoots()).let {
            (it as JsonPrimitive).content
          }
        onLog("serve: simulator session ${session.id}: ${device.id} failed to start: $reason")
        val hint = stderrHint(process)
        val errorSummary = if (hint != null) "$reason — $hint" else reason
        recordRecentLaunch(
          SimulatorRecentLaunchV1(
            mode = "${session.mode.id}:${device.id}",
            outcome = "failed",
            totalMs = (clock() - deviceStartAt).coerceAtLeast(0),
            error = errorSummary.take(240),
          ),
        )
        session.deviceFailures[device] = reason
        session.startingDevices -= device
        session.waiting += device
        session.laneVersion.incrementAndGet()
      } finally {
        releaseBootSlot(session, device)
        session.inFlight.decrementAndGet()
        session.lastActivityMillis = clock()
      }
    }
    return null
  }

  private fun releaseBootSlot(session: Session, device: SimulatorDevice) {
    if (session.bootingDevices.remove(device)) pump()
  }

  /**
   * A client wants [session] now: thaw a paused one, re-queue a hibernated one. Returns whether it
   * is live, so the caller can run its command or tell the client it is coming back.
   */
  fun wake(session: Session): Boolean {
    session.lastInputMillis = clock()
    if (session.stage == SimulatorStage.PAUSED) {
      // Waits out a hibernation in progress (which holds the lock), then sees where it left it.
      synchronized(session) {
        if (session.stage == SimulatorStage.PAUSED) {
          runCatching { session.process?.resume() }
          session.stageAtMillis = clock()
          session.stage = SimulatorStage.LIVE
        }
      }
    }
    when (session.stage) {
      SimulatorStage.HIBERNATED -> {
        synchronized(this) {
          // Only a session the pool still holds is woken: a removed one could never be swept again.
          if (session.stage == SimulatorStage.HIBERNATED && isOpen(session)) {
            if (session.resumable) session.deadlineMillis += clock() - session.stageAtMillis
            session.stage = SimulatorStage.QUEUED
            session.stageAtMillis = clock()
            session.timeline = SimulatorLaunchTimeline(session.stageAtMillis, wake = true)
            session.resuming = true
            session.ready.clear()
            queue.addLast(session)
          }
        }
        pump()
      }
      else -> Unit
    }
    session.lastInputMillis = clock()
    session.lastActivityMillis = clock()
    return session.stage == SimulatorStage.LIVE
  }

  /**
   * Count a command or screenshot into [session], under its lock, so [pause] can never freeze the
   * process tree in the middle of one (the command would then hang to its timeout). Returns its
   * process, or null when it is not live.
   */
  private fun enter(session: Session): SimulatorProcess? =
    synchronized(session) {
      val process = session.process
      if (session.stage != SimulatorStage.LIVE || process == null) return null
      session.inFlight.incrementAndGet()
      process
    }

  /** Freeze an idle session; [wake] undoes it. Never while a command is running. */
  fun pause(session: Session) {
    synchronized(session) {
      if (session.stage != SimulatorStage.LIVE || session.inFlight.get() > 0) return
      runCatching { session.process?.pause() }
      session.stage = SimulatorStage.PAUSED
      session.stageAtMillis = clock()
      session.pauses.incrementAndGet()
    }
  }

  /**
   * End a paused session's process to free its memory, keeping each device's top activity and saved
   * state for [wake] to restore: what `rememberSaveable`, `onSaveInstanceState` and
   * `SavedStateHandle` hold comes back; in-memory state such as a `ViewModel`'s does not.
   */
  fun hibernate(session: Session, evenIfShown: Boolean = false): Boolean {
    // A guest's session is never kept asleep: it ends, and gives up its guest place. Nor is an adb
    // device: what adb installed, pushed and left running is not saved. Nor one on a backend that
    // hands out no state.
    if (!session.sleeps && session.stage == SimulatorStage.PAUSED && session.inFlight.get() == 0) {
      close(
        session.id,
        "${if (session.guest) "a guest's" else if (session.adb) "an adb device's" else "a ${session.backend}"} paused session ends rather than sleeping",
      )
      return true
    }
    val process = session.process ?: return false
    synchronized(session) {
      // Re-checked under the lock wake() and enter() take: a session a viewer has since woken or
      // sent a command to is in use, and is left alone; so is one on screen, unless it has been
      // paused there for long enough ([evenIfShown]).
      if (
        session.stage != SimulatorStage.PAUSED ||
          (!evenIfShown && session.visibleSockets.get() > 0) ||
          session.inFlight.get() > 0
      ) {
        return false
      }
      runCatching { process.resume() }
      for (device in session.devices) {
        runCatching {
          val saved =
            process.command(device, command("savedState"), COMMAND_TIMEOUT_MILLIS) as? JsonObject
          val activity = (saved?.get("activity") as? JsonPrimitive)?.contentOrNull
          val state = (saved?.get("savedState") as? JsonPrimitive)?.contentOrNull
          if (activity != null && state != null) session.restore[device] = activity to state
        }
      }
      keepData(session, process)
      runCatching { process.close() }
      session.process = null
      session.frames.clear()
      session.sideFrames.clear()
      session.sideCapturedDirtyVersion.clear()
      session.dirtyVersion.clear()
      session.capturedDirtyVersion.clear()
      session.lastChangeAt.clear()
      session.videos.clear()
      session.supportsVideo = true
      session.supportsJpeg = true
      session.supportsAudio = true
      // Closed while its state was being saved: it stays closed (close() does not wait on this
      // lock).
      if (session.stage.ended || !isOpen(session)) return true
      session.stage = SimulatorStage.HIBERNATED
      session.stageAtMillis = clock()
      session.hibernations.incrementAndGet()
    }
    onLog(
      "serve: simulator session ${session.id} hibernated (saved ${session.restore.keys.map { it.id }})",
    )
    return true
  }

  /**
   * What [session] would resume from elsewhere, device by device: its top activity and saved state
   * (as hibernating keeps them), its display settings, and its app data ([AppDataArchive], from the
   * simulator's `exportData`). The session keeps running.
   */
  fun handOver(session: Session): Map<SimulatorDevice, HandedOver> {
    if (!wake(session)) {
      throw SimulatorCommandException("the session is ${session.stage.id}, not live")
    }
    val process =
      enter(session)
        ?: throw SimulatorCommandException("the session is ${session.stage.id}, not live")
    try {
      return session.devices.associateWith { device ->
        fun ask(cmd: String) =
          process.command(device, command(cmd), HAND_OVER_TIMEOUT_MILLIS) as? JsonObject
        val saved = runCatching { ask("savedState") }.getOrNull()
        val display = runCatching { ask("display") }.getOrNull()
        val data = ask("exportData")
        val zip = (data?.get("zip") as? JsonPrimitive)?.contentOrNull
        HandedOver(
          activity = (saved?.get("activity") as? JsonPrimitive)?.contentOrNull,
          savedState = (saved?.get("savedState") as? JsonPrimitive)?.contentOrNull,
          night = (display?.get("night") as? JsonPrimitive)?.booleanOrNull,
          fontScale =
            (display?.get("fontScale") as? JsonPrimitive)?.contentOrNull?.toDoubleOrNull(),
          data = zip?.let { java.util.Base64.getDecoder().decode(it) },
        )
      }
    } finally {
      session.inFlight.decrementAndGet()
      session.lastActivityMillis = clock()
    }
  }

  fun command(session: Session, decision: SimulatorControlPolicy.Decision.Allowed): JsonElement? {
    if (!wake(session)) {
      throw SimulatorCommandException(
        if (session.stage == SimulatorStage.QUEUED || session.stage.booting)
          "the session is resuming; try again in a moment"
        else "the session is ${session.stage.id}, not live",
      )
    }
    val process =
      enter(session)
        ?: throw SimulatorCommandException("the session is ${session.stage.id}, not live")
    val timeout =
      if (decision.cmd == "touch" || decision.cmd == "scroll") TOUCH_TIMEOUT_MILLIS
      else COMMAND_TIMEOUT_MILLIS
    val began = clock()
    val shownDisplay = session.viewDisplay[decision.device]
    val sent =
      if (
        shownDisplay != null && decision.cmd in ON_SHOWN_DISPLAY && "display" !in decision.command
      )
        JsonObject(decision.command + ("display" to JsonPrimitive(shownDisplay)))
      else decision.command
    // An allowed host is written for the egress proxy before the jail lets the app at it, and taken
    // back if the session never heard the answer; a denied or forgotten one is taken back after.
    val hostAnswer = decision.cmd == SimulatorHostApprovals.COMMAND && egressGrants != null
    val allowing =
      try {
        if (hostAnswer)
          SimulatorHostApprovals.hosts(decision.command, "allow").also {
            if (it.isNotEmpty()) egressGrants!!.allow(session.id, it)
          }
        else emptyList()
      } catch (e: Exception) {
        session.inFlight.decrementAndGet()
        if (e is SimulatorCommandException) throw e
        throw SimulatorCommandException(e.message ?: "$e")
      }
    val result =
      try {
        process.command(decision.device, sent, timeout).also {
          if (hostAnswer) {
            val taken =
              SimulatorHostApprovals.hosts(decision.command, "deny") +
                SimulatorHostApprovals.hosts(decision.command, "forget")
            if (taken.isNotEmpty()) egressGrants!!.revoke(session.id, taken)
          }
        }
      } catch (e: Throwable) {
        if (allowing.isNotEmpty()) runCatching { egressGrants!!.revoke(session.id, allowing) }
        throw e
      } finally {
        session.inFlight.decrementAndGet()
        session.lastActivityMillis = clock()
        if (clock() - began > SLOW_COMMAND_MILLIS) {
          onLog(
            "serve: simulator ${session.id}: ${decision.cmd} on ${decision.device.id} took ${clock() - began}ms",
          )
        }
      }
    session.dirtyVersion.computeIfAbsent(decision.device) { AtomicLong() }.incrementAndGet()
    return result?.let { SimulatorControlPolicy.redact(it, runtime.hostRoots()) }
  }

  /**
   * Shows [display] in [device]'s view, one of the displays its `info` listed (its own, its
   * connected glasses'), and sends that view's input there: frames are of it from now on, and a
   * viewer is sent the new lane. False for a display the device does not have.
   */
  fun view(session: Session, device: SimulatorDevice, display: Int): Boolean {
    val listed = session.displayLists[device] ?: return false
    val shown = listed.firstOrNull { it.id == display } ?: return false
    synchronized(session.frameLocks.getValue(device)) {
      if (shown.id == listed.first().id) session.viewDisplay.remove(device)
      else session.viewDisplay[device] = shown.id
      session.displays[device] =
        Display(
          shown.widthPx,
          shown.heightPx,
          shown.id == listed.first().id && session.displays[device]?.round == true,
        )
      session.frames.remove(device)
      session.videos.remove(device to null)
      session.dirtyVersion.computeIfAbsent(device) { AtomicLong() }.incrementAndGet()
    }
    session.lastInputMillis = clock()
    session.laneVersion.incrementAndGet()
    return true
  }

  /**
   * How often [session]'s frames are worth taking now: fast during input and while pixels are still
   * changing (e.g. a fling or scroll animation), slower once the screen settles. Unchanged frames
   * skip compression in the simulator (`ifNoneMatch`), so idle checks cost <1 ms.
   */
  fun frameIntervalFor(session: Session): Long {
    val now = clock()
    val sinceInput = now - session.lastInputMillis
    val sinceChange = session.lastChangeAt.values.maxOrNull()?.let { now - it } ?: Long.MAX_VALUE
    val sinceActive = minOf(sinceInput, sinceChange)
    return when {
      sinceActive < 1_500 -> frameIntervalMillis
      sinceActive < 5_000 -> maxOf(frameIntervalMillis * 3, 100L)
      sinceActive < 15_000 -> maxOf(frameIntervalMillis * 9, 300L)
      else -> maxOf(frameIntervalMillis * 30, 1_000L)
    }
  }

  /**
   * Whether [device] is actively moving (recent input or recent pixel change), so a streaming
   * viewer benefits from fast JPEG frames before upgrading to a lossless PNG once still.
   */
  internal fun isActive(session: Session, device: SimulatorDevice): Boolean {
    val now = clock()
    val sinceInput = now - session.lastInputMillis
    val sinceChange = session.lastChangeAt[device]?.let { now - it } ?: Long.MAX_VALUE
    return minOf(sinceInput, sinceChange) < SETTLE_UPGRADE_MILLIS
  }

  /**
   * [device]'s current frame: the cached one while it is fresher than [frameIntervalFor], else a
   * new screenshot. One screenshot at a time per device, so ten viewers cost one. A paused session
   * is not woken for a frame: its last one stands.
   */
  fun frame(
    session: Session,
    device: SimulatorDevice,
    force: Boolean = false,
    format: String = "png",
    quality: Int = STREAM_JPEG_QUALITY,
  ): Frame? {
    if (session.stage != SimulatorStage.LIVE && !force) return session.frames[device]
    val process =
      (if (force) session.process?.also { session.inFlight.incrementAndGet() } else enter(session))
        ?: return session.frames[device]
    try {
      if (!process.alive) return null
      return shoot(session, process, device, force, format, quality)?.also {
        offerStartup(session, it)
      }
    } finally {
      session.inFlight.decrementAndGet()
    }
  }

  /**
   * One screenshot of [device] as a viewer with a vision deficiency would see it (the `screenshot`
   * command's `vision` and `radius`), taken outside the frame cache: the frames a viewer streams
   * stay unfiltered. Null when the session has no running process.
   *
   * @throws SimulatorCommandException when the simulator refuses it, such as an unknown kind.
   */
  fun visionShot(
    session: Session,
    device: SimulatorDevice,
    vision: JsonElement,
    radius: JsonElement?,
  ): JsonObject? {
    val process = session.process?.also { session.inFlight.incrementAndGet() } ?: return null
    try {
      if (!process.alive) return null
      val req = buildJsonObject {
        put("cmd", "screenshot")
        put("vision", vision)
        if (radius != null) put("radius", radius)
        session.viewDisplay[device]?.let { put("display", it) }
      }
      return process.command(device, req, SCREENSHOT_TIMEOUT_MILLIS) as? JsonObject
    } finally {
      session.inFlight.decrementAndGet()
    }
  }

  /**
   * The displays [device] has besides the one its view shows: a phone's connected AI glasses, an
   * external display. A viewer that asks for them ([sideFrame]) shows each beside the device's own.
   */
  fun sideDisplays(session: Session, device: SimulatorDevice): List<ShownDisplay> {
    val listed = session.displayLists[device] ?: return emptyList()
    val shown = session.viewDisplay[device] ?: listed.first().id
    return listed.filter { it.id != shown }
  }

  /**
   * A frame of [display], one of [device]'s [sideDisplays], cached as [frame]'s are: one screenshot
   * at a time per device, and none while nothing changed. A paused session is not woken for it.
   */
  fun sideFrame(
    session: Session,
    device: SimulatorDevice,
    display: Int,
    format: String = "png",
    quality: Int = STREAM_JPEG_QUALITY,
  ): Frame? {
    val key = device to display
    if (session.stage != SimulatorStage.LIVE) return session.sideFrames[key]
    val process = enter(session) ?: return session.sideFrames[key]
    try {
      if (!process.alive) return null
      return shoot(session, process, device, force = false, format, quality, side = display)
    } finally {
      session.inFlight.decrementAndGet()
    }
  }

  /**
   * Pulls [device]'s live audio level and (when [wantPcm] is true) newly rendered 16-bit LE PCM
   * bytes after [sinceSeq]. Does not wake a paused session and gracefully disables itself for
   * simulators or fakes that do not support `audio` pull.
   */
  fun audio(
    session: Session,
    device: SimulatorDevice,
    sinceSeq: Long,
    wantPcm: Boolean,
  ): AudioChunk? {
    if (session.stage != SimulatorStage.LIVE || !session.supportsAudio) return null
    val process = enter(session) ?: return null
    try {
      if (!process.alive) return null
      val req = buildJsonObject {
        put("cmd", "audio")
        put("pull", true)
        put("sinceSeq", sinceSeq)
        put("pcm", wantPcm)
      }
      val raw =
        try {
          process.command(device, req, AUDIO_PULL_TIMEOUT_MILLIS) as? JsonObject
        } catch (e: SimulatorCommandException) {
          val msg = e.message.orEmpty().lowercase()
          if ("unknown" in msg || "unsupported" in msg) session.supportsAudio = false
          return null
        }
          ?: run {
            session.supportsAudio = false
            return null
          }
      val seq =
        (raw["seq"] as? JsonPrimitive)?.longOrNull
          ?: run {
            session.supportsAudio = false
            return null
          }
      val playing = (raw["playing"] as? JsonPrimitive)?.booleanOrNull ?: false
      val level = (raw["level"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
      val sampleRate = (raw["sampleRate"] as? JsonPrimitive)?.intOrNull ?: 44_100
      val channels = (raw["channels"] as? JsonPrimitive)?.intOrNull ?: 2
      val pcmBase64 = (raw["pcmBase64"] as? JsonPrimitive)?.contentOrNull
      val pcm =
        if (!pcmBase64.isNullOrEmpty()) {
          runCatching { Base64.getDecoder().decode(pcmBase64) }.getOrElse { ByteArray(0) }
        } else {
          ByteArray(0)
        }
      return AudioChunk(
        device = device,
        playing = playing,
        level = level.coerceIn(0.0, 1.0),
        seq = seq,
        sampleRate = sampleRate,
        channels = channels,
        pcm16 = pcm,
        pcmBase64 = pcmBase64,
      )
    } finally {
      session.inFlight.decrementAndGet()
    }
  }

  private fun shoot(
    session: Session,
    process: SimulatorProcess,
    device: SimulatorDevice,
    force: Boolean,
    format: String,
    quality: Int,
    side: Int? = null,
  ): Frame? {
    val key = side?.let { device to it }
    fun store(frame: Frame): Frame = frame.also {
      if (key != null) session.sideFrames[key] = it else session.frames[device] = it
    }
    fun captured(version: Long) {
      if (key != null) session.sideCapturedDirtyVersion[key] = version
      else session.capturedDirtyVersion[device] = version
    }
    synchronized(session.frameLocks.getValue(device)) {
      val startedAt = clock()
      val cached = if (key != null) session.sideFrames[key] else session.frames[device]
      val effectiveFormat = if (format == "jpeg" && session.supportsJpeg) "jpeg" else "png"
      // Upgrade a lossy streaming JPEG to lossless PNG once the screen settles, but never
      // downgrade an unchanged crisp PNG to JPEG when a periodic redraw briefly flips `isActive`.
      val upgradingToPng = cached != null && cached.codec == "jpeg" && effectiveFormat == "png"
      val dirtyVer = session.dirtyVersion[device]?.get() ?: 0L
      val capturedVer =
        if (key != null) session.sideCapturedDirtyVersion[key]
        else session.capturedDirtyVersion[device]
      val dirty = dirtyVer != (capturedVer ?: 0L)
      if (
        !force &&
          !dirty &&
          !upgradingToPng &&
          cached != null &&
          startedAt - cached.takenAtMillis < frameIntervalFor(session) / 2
      ) {
        return cached
      }
      val sendIfNoneMatch = cached != null && cached.rawDigest && !upgradingToPng
      val shownDisplay = side ?: session.viewDisplay[device]
      val req =
        if (effectiveFormat == "png" && !sendIfNoneMatch && shownDisplay == null) {
          command("screenshot")
        } else {
          buildJsonObject {
            put("cmd", "screenshot")
            if (shownDisplay != null) put("display", shownDisplay)
            if (effectiveFormat != "png") {
              put("format", effectiveFormat)
              put("quality", quality)
            }
            if (sendIfNoneMatch) {
              put("ifNoneMatch", cached.digest)
            }
          }
        }
      val shot =
        process.command(device, req, SCREENSHOT_TIMEOUT_MILLIS) as? JsonObject ?: return cached
      if ((shot["unchanged"] as? JsonPrimitive)?.booleanOrNull == true && cached != null) {
        captured(dirtyVer)
        return store(cached.copy(takenAtMillis = startedAt))
      }
      val codec = (shot["codec"] as? JsonPrimitive)?.contentOrNull ?: "png"
      if (effectiveFormat == "jpeg" && codec != "jpeg") {
        // Older simulator or test fake that ignores `format`: stop requesting JPEG for this
        // session.
        session.supportsJpeg = false
      }
      val data =
        (shot["data"] as? JsonPrimitive)?.contentOrNull
          ?: (shot["jpeg"] as? JsonPrimitive)?.contentOrNull
          ?: (shot["png"] as? JsonPrimitive)?.contentOrNull
          ?: return cached
      val rawDigest = (shot["digest"] as? JsonPrimitive)?.contentOrNull
      val digest = rawDigest ?: sha256(data)
      if (cached != null && cached.digest == digest && (cached.codec == codec || !upgradingToPng)) {
        captured(dirtyVer)
        return store(cached.copy(takenAtMillis = startedAt))
      }
      if (cached == null || cached.digest != digest && cached.digest != MOVED_ON) {
        session.lastChangeAt[device] = clock()
      }
      captured(dirtyVer)
      return Frame(
          device = device,
          seq = seq.incrementAndGet(),
          pngBase64 = data,
          widthPx = (shot["width"] as? JsonPrimitive)?.intOrNull ?: 0,
          heightPx = (shot["height"] as? JsonPrimitive)?.intOrNull ?: 0,
          digest = digest,
          takenAtMillis = startedAt,
          codec = codec,
          rawDigest = rawDigest != null,
          display = side,
        )
        .let(::store)
    }
  }

  /**
   * [device]'s screen as H.264 while it moves: the access units a viewer that has those up to
   * [after] (null for none) still needs, oldest first, and none when nothing changed. As with
   * [frame], one screenshot at a time per device serves every viewer: each unit is kept for those
   * who have not had it. With [side], one of the [sideDisplays].
   *
   * Null when the session has no video: its simulator's host has no encoder, or it is paused. The
   * viewer then takes [frame]s.
   */
  fun video(
    session: Session,
    device: SimulatorDevice,
    after: Long?,
    side: Int? = null,
  ): List<Frame>? {
    if (!session.supportsVideo || session.stage != SimulatorStage.LIVE) return null
    val process = enter(session) ?: return null
    try {
      if (!process.alive) return null
      synchronized(session.frameLocks.getValue(device)) {
        val video = session.videos.computeIfAbsent(device to side) { SimulatorVideo() }
        val startedAt = clock()
        val dirty = session.dirtyVersion[device]?.get() ?: 0L
        val needsKey = video.after(after) == null
        if (
          needsKey ||
            dirty != video.dirtyVersion ||
            startedAt - video.takenAtMillis >= frameIntervalFor(session) / 2
        ) {
          // A screen that viewers have as a lossless image needs no video until it moves again.
          val image =
            if (side != null) session.sideFrames[device to side] else session.frames[device]
          val still = image?.takeIf {
            it.codec == "png" && it.rawDigest && it.seq > (video.newest?.seq ?: 0)
          }
          val known = still ?: video.newest.takeUnless { needsKey }
          val req = buildJsonObject {
            put("cmd", "screenshot")
            (side ?: session.viewDisplay[device])?.let { put("display", it) }
            put("format", VIDEO_CODEC)
            put("quality", STREAM_JPEG_QUALITY)
            if (needsKey) put("key", true)
            if (known != null) put("ifNoneMatch", known.digest)
          }
          val shot =
            process.command(device, req, SCREENSHOT_TIMEOUT_MILLIS) as? JsonObject ?: return null
          video.takenAtMillis = startedAt
          video.dirtyVersion = dirty
          if ((shot["unchanged"] as? JsonPrimitive)?.booleanOrNull != true) {
            val data = (shot["data"] as? JsonPrimitive)?.contentOrNull
            val digest = (shot["digest"] as? JsonPrimitive)?.contentOrNull
            if (
              (shot["codec"] as? JsonPrimitive)?.contentOrNull != VIDEO_CODEC ||
                data == null ||
                digest == null
            ) {
              // A simulator that has no encoder, or is older than this.
              session.supportsVideo = false
              session.videos.clear()
              return null
            }
            if (digest != video.newest?.digest) session.lastChangeAt[device] = clock()
            video.add(
              Frame(
                device = device,
                seq = seq.incrementAndGet(),
                pngBase64 = data,
                widthPx = (shot["width"] as? JsonPrimitive)?.intOrNull ?: 0,
                heightPx = (shot["height"] as? JsonPrimitive)?.intOrNull ?: 0,
                digest = digest,
                takenAtMillis = startedAt,
                codec = VIDEO_CODEC,
                rawDigest = true,
                display = side,
                key = (shot["key"] as? JsonPrimitive)?.booleanOrNull ?: false,
              ),
            )
            // The image taken before it is behind the video now: the one a viewer gets once the
            // screen rests is a new one, though the screen may be back where it was.
            if (side != null)
              session.sideFrames.computeIfPresent(device to side) { _, f -> f.movedOn() }
            else session.frames.computeIfPresent(device) { _, f -> f.movedOn() }
          }
        }
        return video.after(after).orEmpty()
      }
    } finally {
      session.inFlight.decrementAndGet()
    }
  }

  private fun Frame.movedOn(): Frame = copy(digest = MOVED_ON, takenAtMillis = 0, rawDigest = false)

  /**
   * Called with each device's startup screen: its first frame at least [STARTUP_SETTLE_MILLIS]
   * after a fresh boot went live, once per session and device. Null for none.
   */
  @Volatile var onStartupFrame: ((Session, Frame) -> Unit)? = null

  private fun offerStartup(session: Session, frame: Frame) {
    val callback = onStartupFrame ?: return
    // The app's picture is of what a start gives by default, not of a backend picked for a look.
    if (!session.usualBackend) return
    val liveAt = session.firstLiveAtMillis ?: return
    val since = clock() - liveAt
    if (since < STARTUP_SETTLE_MILLIS || since > STARTUP_WINDOW_MILLIS) return
    if (!session.startupOffered.add(frame.device)) return
    runCatching { callback(session, frame) }.onFailure { onLog("simulator startup frame: $it") }
  }

  fun touch(session: Session) {
    session.lastActivityMillis = clock()
  }

  fun attach(session: Session) {
    session.sockets.incrementAndGet()
    session.visibleSockets.incrementAndGet()
    session.detachedSinceMillis = null
    session.hiddenSinceMillis = null
    session.lastActivityMillis = clock()
    wake(session)
  }

  /** A socket's page became hidden or visible again. */
  fun visibility(session: Session, visible: Boolean) {
    if (visible) {
      session.visibleSockets.incrementAndGet()
      session.hiddenSinceMillis = null
      wake(session)
    } else if (session.visibleSockets.decrementAndGet() <= 0) {
      session.visibleSockets.set(0)
      session.hiddenSinceMillis = clock()
    }
  }

  fun detach(session: Session, wasVisible: Boolean) {
    if (wasVisible && session.visibleSockets.decrementAndGet() <= 0) {
      session.visibleSockets.set(0)
      session.hiddenSinceMillis = clock()
    }
    if (session.sockets.decrementAndGet() <= 0) {
      session.sockets.set(0)
      session.detachedSinceMillis = clock()
      session.lastActivityMillis = clock()
    }
  }

  /**
   * Connects to [session]'s adb transport. While the connection is open the session is neither
   * paused nor abandoned, whether or not a page shows it; [AdbConnection.received] is its input, so
   * one that carries nothing for [idleMillis] ends as any idle session does.
   *
   * @throws SimulatorCommandException when it is not an adb device, not live, or
   *   [MAX_ADB_CONNECTIONS] are open already.
   */
  fun connectAdb(session: Session): AdbConnection {
    if (!session.adb) throw SimulatorCommandException("this session is not an adb device")
    if (adbConnections.incrementAndGet() > MAX_ADB_CONNECTIONS) {
      adbConnections.decrementAndGet()
      throw SimulatorCommandException(
        "$MAX_ADB_CONNECTIONS adb connections are open on this server already",
      )
    }
    var process: SimulatorProcess? = null
    try {
      wake(session)
      process =
        enter(session)
          ?: throw SimulatorCommandException("the session is ${session.stage.id}, not live")
      val connection = AdbConnection(session, process.connectAdb())
      attach(session)
      onLog("serve: simulator session ${session.id}: adb connected")
      return connection
    } catch (e: Throwable) {
      if (process != null) session.inFlight.decrementAndGet()
      adbConnections.decrementAndGet()
      throw e
    }
  }

  private val adbConnections = AtomicInteger(0)

  /** An open connection to a session's adb ([connectAdb]), counted until it is closed. */
  inner class AdbConnection
  internal constructor(private val session: Session, val channel: SocketChannel) : AutoCloseable {
    private val closed = java.util.concurrent.atomic.AtomicBoolean(false)

    /** The client sent something: the session is in use. */
    fun received() {
      val now = clock()
      session.lastInputMillis = now
      session.lastActivityMillis = now
    }

    override fun close() {
      if (!closed.compareAndSet(false, true)) return
      runCatching { channel.close() }
      session.inFlight.decrementAndGet()
      adbConnections.decrementAndGet()
      detach(session, wasVisible = true)
      onLog("serve: simulator session ${session.id}: adb disconnected")
    }
  }

  /**
   * Ends session [id]. One that keeps its app data ([Session.keepAs]) does so first, on a thread of
   * the pool's: the answer then completes with why it was not kept, or null once it is.
   */
  fun close(id: String, why: String = "closed"): CompletableFuture<String?>? {
    val session = sessions[id] ?: return null
    // Its save is on record before anyone finds it closed: its owner's next session waits for it.
    val saving =
      synchronized(session.closeLock) {
        if (session.closing) return null
        session.closing = true
        if (session.keeping) CompletableFuture<String?>().also { savings[session] = it } else null
      }
    sessions.remove(id)
    val was = session.stage
    synchronized(this) { queue.remove(session) }
    session.stage = SimulatorStage.CLOSED
    session.stageAtMillis = clock()
    finishLaunch(session, "closed")
    if (saving == null) runCatching { session.process?.close() }
    else starter.execute { finishKeeping(session, was, saving) }
    egressGrants?.let { runCatching { it.end(session.id) } }
    session.recordings.values.forEach { runCatching { it.delete() } }
    session.recordings.clear()
    session.listeners.clear()
    onLog("serve: simulator session $id ended (was ${was.id}): $why")
    pump()
    // A copy: a caller that stops waiting cancels its own, not what the next session waits for.
    return saving?.copy()
  }

  /** Keeps a closed [session]'s app data if its app was up, then ends its process. */
  private fun finishKeeping(
    session: Session,
    was: SimulatorStage,
    saving: CompletableFuture<String?>,
  ) {
    var problem: String? = null
    try {
      // A hibernation in progress holds this lock; it keeps the data itself, and ends the process.
      synchronized(session) {
        val process = session.process
        problem =
          when {
            was == SimulatorStage.HIBERNATED || (was == SimulatorStage.PAUSED && process == null) ->
              session.kept?.takeIf { it.state == SimulatorKeptStateV1.FAILED }?.reason
            process == null || (was != SimulatorStage.LIVE && was != SimulatorStage.PAUSED) ->
              "the app was not running, so what was kept before is unchanged"
            else -> {
              if (was == SimulatorStage.PAUSED) runCatching { process.resume() }
              keepData(session, process)
            }
          }
      }
    } finally {
      runCatching { session.process?.close() }
      savings.remove(session)
      saving.complete(problem)
      pump()
    }
  }

  /** Apply the idle tiers, measure what runs, and admit whatever now fits. */
  fun sweep() {
    val now = clock()
    runCatching { kept?.sweep() }.onFailure { onLog("serve: kept data: $it") }
    for (session in sessions.values) {
      val asleep = session.stage == SimulatorStage.HIBERNATED
      // Set when the reason is idleness or abandonment, which a resumable session sleeps through.
      var idle = false
      val why =
        when {
          now >= session.deadlineMillis && !(asleep && session.resumable) ->
            "reached its time limit"
          session.stage == SimulatorStage.FAILED &&
            now - session.stageAtMillis > detachedGraceMillis -> "failed"
          asleep && session.resumable ->
            if (
              now - maxOf(session.stageAtMillis, session.lastActivityMillis) > keepHibernatedMillis
            )
              "asleep for ${keepHibernatedMillis / 60_000} minutes"
            else null
          // Abandonment is judged from when a session went live: a boot, however slow, is bounded
          // by bootTimeoutMillis instead, and a queued one costs nothing.
          !session.stage.booting &&
            session.stage != SimulatorStage.QUEUED &&
            session.inFlight.get() == 0 &&
            session.detachedSinceMillis?.let {
              now - maxOf(it, session.lastActivityMillis) > detachedGraceMillis
            } == true ->
            "no viewer for ${(now - maxOf(session.detachedSinceMillis!!, session.lastActivityMillis)) / 1000}s"
              .also { idle = true }
          !session.stage.ended &&
            !session.stage.booting &&
            session.stage != SimulatorStage.QUEUED &&
            now - session.lastInputMillis > idleMillis ->
            "no input for ${idleMillis / 1000}s".also { idle = true }
          else -> null
        }
      if (why != null) {
        if (idle && session.resumable && !asleep) {
          // Its launch can come back: put it to sleep with its state, rather than end it. One that
          // cannot be paused yet (a command running) is tried again at the next sweep.
          pause(session)
          if (hibernate(session, evenIfShown = true)) {
            onLog("serve: simulator session ${session.id} asleep: $why")
          }
          continue
        }
        close(session.id, why)
        continue
      }
      // Paused long enough: end its process, keeping its state, rather than hold its memory.
      if (
        session.stage == SimulatorStage.PAUSED && now - session.stageAtMillis > hibernateAfterMillis
      ) {
        hibernate(session, evenIfShown = true)
        continue
      }
      if (session.stage == SimulatorStage.LIVE) {
        if (session.process?.alive == false) {
          failExited(session, session.process!!)
          continue
        }
        // Hidden for a while, and nobody (an agent over REST included) has asked anything lately.
        val hidden =
          session.hiddenSinceMillis?.let {
            now - maxOf(it, session.lastActivityMillis) > pauseHiddenMillis
          } == true
        if (hidden || now - session.lastInputMillis > pauseIdleMillis) pause(session)
      }
      if (session.stage.holdsMemory) measure(session, now)
    }
    pump()
  }

  private fun measure(session: Session, now: Long) {
    val process = session.process ?: return
    val pids = process.pids()
    val sample =
      runCatching { if (pids.isNotEmpty()) meter(pids) else process.sample() }.getOrNull() ?: return
    session.rssMb = sample.rssMb
    session.cpuSample?.let { (at, cpu) ->
      if (now > at)
        session.cpuPercent =
          ((sample.cpuSeconds - cpu) / ((now - at) / 1000.0) * 100).coerceAtLeast(0.0)
    }
    session.cpuSample = now to sample.cpuSeconds
    if (session.stage == SimulatorStage.LIVE || session.stage == SimulatorStage.PAUSED) {
      val key = estimateKey(session.appId, session.mode, session.adb, session.backend)
      estimates.merge(key, sample.rssMb.toDouble()) { old, new ->
        maxOf(new, old * 0.8 + new * 0.2)
      }
    }
  }

  /** The pool as an operator reads it. */
  fun capacityStatus(): SimulatorCapacityV1 {
    val open = sessions.values.filter { !it.stage.ended }
    val running = open.filter { it.stage.holdsMemory }
    return SimulatorCapacityV1(
      maxSessions = capacity.maxSessions,
      memoryBudgetMb = capacity.memoryBudgetMb,
      memoryChargedMb = running.sumOf(::chargeMb),
      maxConcurrentBoots = capacity.maxConcurrentBoots,
      maxQueued = capacity.maxQueued,
      maxPerOwner = capacity.maxPerOwner,
      maxGuestUsers = capacity.maxGuestUsers,
      guestUsers = open.filter { it.guest }.mapNotNull { it.ownerKey }.toSet().size,
      running = running.size,
      live = open.count { it.stage == SimulatorStage.LIVE },
      booting = open.count { it.stage.booting },
      paused = open.count { it.stage == SimulatorStage.PAUSED },
      hibernated = open.count { it.stage == SimulatorStage.HIBERNATED },
      queued = open.count { it.stage == SimulatorStage.QUEUED },
      cpuPercent = running.sumOf { it.cpuPercent ?: 0.0 },
      estimatesMb =
        SimulatorMode.entries.associate { it.id to DEFAULT_ESTIMATE_MB.getValue(it) } +
          estimates.mapValues { it.value.toLong() },
    )
  }

  override fun close() {
    sweeper.shutdownNow()
    responder.shutdownNow()
    val saving = sessions.keys.toList().mapNotNull { close(it, "server stopping") }
    // Within what a service manager gives a stopping process before it kills it.
    runCatching {
      CompletableFuture.allOf(*(saving + savings.values).toTypedArray())
        .get(STOPPING_KEEP_MILLIS, TimeUnit.MILLISECONDS)
    }
    starter.shutdownNow()
  }

  companion object {
    const val DEFAULT_MAX_SESSIONS = 8

    /**
     * Adb connections open at once, on the whole server: each takes one of the runner's few
     * connections ([SimulatorRunner.MAX_CONNECTIONS]), of which sim-web keeps the others.
     */
    const val MAX_ADB_CONNECTIONS = 2

    /** What an adb device is charged above its mode's estimate, MB: the CLI's own JVM. */
    private const val ADB_ESTIMATE_MB = 400L

    /**
     * What each device of a session on another backend is charged before it is measured, MB:
     * apksim's engine took about 270 for a small app, the CLI starting it 90 and the bridge to it
     * about 100.
     */
    private const val BACKEND_ESTIMATE_MB = 600L

    /**
     * What a session is charged before it is measured, MB. Measured on the released CLI: a trivial
     * phone 540-610, watch 540-580, paired 1000-1050; a real Compose app's simulator adds several
     * hundred more (`docs/design/SIMULATOR.md`). Erring high keeps the first sessions of a new app
     * from overcommitting; [estimateMb] replaces these with what each app really uses.
     */
    val DEFAULT_ESTIMATE_MB: Map<SimulatorMode, Long> =
      mapOf(
        SimulatorMode.PHONE to 900,
        SimulatorMode.WATCH to 800,
        SimulatorMode.PAIRED to 1_700,
        SimulatorMode.TV to 900,
        SimulatorMode.GLIMMER to 900,
        SimulatorMode.XR to 900,
        SimulatorMode.QUEST to 900,
        SimulatorMode.CAR to 900,
      )

    /**
     * Half the machine, at least 2 GB: the server, its daemons and the page cache need the rest.
     */
    fun defaultMemoryBudgetMb(): Long {
      val total =
        (java.lang.management.ManagementFactory.getOperatingSystemMXBean()
            as? com.sun.management.OperatingSystemMXBean)
          ?.totalMemorySize ?: 0L
      return (total / (1L shl 20) / 2).coerceAtLeast(2_048)
    }

    private const val MAX_DIAGNOSTICS = 42
    private const val BOOT_POLL_MILLIS = 100L
    private const val INFO_TIMEOUT_MILLIS = 30_000L

    /**
     * Commands that act on a display: sent to the display a device's view shows ([view]) when they
     * name none.
     */
    private val ON_SHOWN_DISPLAY =
      setOf(
        "touch",
        "tap",
        "longPress",
        "swipe",
        "scroll",
        "key",
        "text",
        "back",
        "find",
        "hierarchy",
        "composition",
        "theme",
        "data",
        "nodeAt",
        "wait",
        "displayList",
      )
    private const val SCREENSHOT_TIMEOUT_MILLIS = 30_000L
    /** How long after a fresh boot goes live its startup screen is taken: past a splash. */
    internal const val STARTUP_SETTLE_MILLIS = 3_000L
    /** After this, a session's frames are no longer its startup screen. */
    internal const val STARTUP_WINDOW_MILLIS = 60_000L
    private const val AUDIO_PULL_TIMEOUT_MILLIS = 2_000L
    private const val COMMAND_TIMEOUT_MILLIS = 60_000L
    /** Packing an app's data can copy many files: longer than a command. */
    private const val HAND_OVER_TIMEOUT_MILLIS = 120_000L
    /** The same as a session ends, where its owner's next one may be waiting for it. */
    private const val KEEP_TIMEOUT_MILLIS = 30_000L
    /** How long that next one waits: a pair's two devices, and storing them. */
    private const val KEEP_WAIT_MILLIS = 2 * KEEP_TIMEOUT_MILLIS + 10_000L
    private const val STOPPING_KEEP_MILLIS = 8_000L
    private const val FORGOTTEN = "the app data was deleted while the session ran"
    private val STARTED = AtomicLong(0)
    /** A responder's send: an answer that takes longer is not one a device would give. */
    private const val RESPONSE_TIMEOUT_MILLIS = 10_000L
    private const val TOUCH_TIMEOUT_MILLIS = 10_000L
    private const val SLOW_COMMAND_MILLIS = 5_000L
    /** How long after motion stops before upgrading a JPEG streaming frame to lossless PNG. */
    internal const val SETTLE_UPGRADE_MILLIS = 250L
    internal const val STREAM_JPEG_QUALITY = 82
    /** The `codec` of a [video] unit, and what a viewer's `hello` lists to be sent them. */
    internal const val VIDEO_CODEC = "h264"
    /** The digest of an image that video has gone past: it matches no screen. */
    private const val MOVED_ON = ""
    private val RANDOM = SecureRandom()

    internal fun command(name: String) = JsonObject(mapOf("cmd" to JsonPrimitive(name)))

    internal fun token(bytes: Int): String =
      Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(ByteArray(bytes).also(RANDOM::nextBytes))

    private fun sha256(text: String): String =
      MessageDigest.getInstance("SHA-256").digest(text.toByteArray()).joinToString("") {
        "%02x".format(it)
      }
  }
}

/** Resident memory and CPU time of a process tree, from Linux `/proc`. */
object ProcessMeter {
  data class Sample(val rssMb: Long, val cpuSeconds: Double)

  private const val PAGE_BYTES = 4096L
  private const val CLOCK_TICKS = 100.0

  fun sample(pids: List<Long>): Sample? {
    if (!File("/proc/self/statm").isFile) return null
    var rssPages = 0L
    var ticks = 0L
    for (pid in pids) {
      runCatching {
        rssPages += File("/proc/$pid/statm").readText().split(' ')[1].toLong()
        val fields = File("/proc/$pid/stat").readText().substringAfterLast(')').trim().split(' ')
        ticks += fields[11].toLong() + fields[12].toLong()
      }
    }
    return Sample(rssPages * PAGE_BYTES / (1L shl 20), ticks / CLOCK_TICKS)
  }
}

@kotlinx.serialization.Serializable
data class SimulatorCapacityV1(
  val schema: String = "compose-preview/simulator-capacity/v1",
  val maxSessions: Int,
  val memoryBudgetMb: Long,
  /** What running sessions are charged: measured RSS, or the estimate until measured. */
  val memoryChargedMb: Long,
  val maxConcurrentBoots: Int,
  val maxQueued: Int,
  val maxPerOwner: Int,
  /** Guests with an open session at once (0: none admitted), and how many have one now. */
  val maxGuestUsers: Int = 0,
  val guestUsers: Int = 0,
  val running: Int,
  val live: Int,
  val booting: Int,
  val paused: Int,
  val hibernated: Int,
  val queued: Int,
  /** CPU of every running session together, percent of one core. */
  val cpuPercent: Double,
  /** What a session of each mode (or `app/mode`, once measured) is charged up front, MB. */
  val estimatesMb: Map<String, Long>,
)

@kotlinx.serialization.Serializable
data class SimulatorSessionStatusV1(
  val schema: String = "compose-preview/simulator-session/v1",
  val sessionId: String,
  val appId: String,
  val mode: String,
  /** The release the session runs; absent for an uploaded APK. */
  val version: String? = null,
  /** What its viewer may send: `viewer` or `operator`. */
  val tier: String? = null,
  val devices: List<String>,
  val stage: String,
  val step: Int,
  val steps: Int = SimulatorStage.STEPS,
  val label: String,
  val elapsedMillis: Long,
  val remainingMillis: Long,
  /** While [stage] is `queued`: sessions ahead of this one. */
  val queueAhead: Int? = null,
  val code: String? = null,
  val reason: String? = null,
  val diagnostics: List<String>? = null,
  val displays: Map<String, SimulatorDisplayV1> = emptyMap(),
  val rssMb: Long? = null,
  val cpuPercent: Double? = null,
  val pauses: Int = 0,
  val hibernations: Int = 0,
  /**
   * Each of the mode's devices: `waiting` (deferred, not asked for), `starting`, or `running` (on
   * screen; [stage] says how). Every device is `running` in a session that deferred none.
   */
  val deviceStates: Map<String, String> = emptyMap(),
  /** Why a device asked for later did not start, by device; it is `waiting` again. */
  val deviceErrors: Map<String, String> = emptyMap(),
  /**
   * Where its launch is ([SimulatorBootPhase]): finer than [stage] while it boots, `live` once up.
   */
  val phase: String? = null,
  /**
   * How far its launch is, 0 to 1, by what this app's launches usually take in each phase; absent
   * while it waits in the queue and once it is up. It never goes back.
   */
  val progress: Double? = null,
  /** About how long its launch has to go, by the same measure; absent with [progress]. */
  val etaMillis: Long? = null,
  /** Its launch's phases so far: when each began, from the request (or wake), and for how long. */
  val launchPhases: List<SimulatorLaunchPhaseV1> = emptyList(),
  /** What became of the kept app data it asked for; absent for one that asked for none. */
  val kept: SimulatorKeptStateV1? = null,
)

/** A session's app data kept between sessions ([SimulatorKeptData]), as its viewer is told. */
@kotlinx.serialization.Serializable
data class SimulatorKeptStateV1(
  /** [NEW], [RESTORED], [REFUSED], [FORGOTTEN] or [FAILED]. */
  val state: String,
  /** For [RESTORED], when what it started from was kept. */
  val savedAtEpochMillis: Long? = null,
  /** For [REFUSED] and [FAILED], why. */
  val reason: String? = null,
) {
  companion object {
    /** Nothing was kept before; this session's is, as it ends. */
    const val NEW = "new"
    /** It started from what was kept, and its own is kept as it ends. */
    const val RESTORED = "restored"
    /** What was kept is another signer's: it started empty and keeps nothing. */
    const val REFUSED = "refused"
    /** Its owner deleted what was kept while it ran: it keeps nothing. */
    const val FORGOTTEN = "forgotten"
    /** The data could not be read, put back or kept; what was kept before is as it was. */
    const val FAILED = "failed"
  }
}

@kotlinx.serialization.Serializable
data class SimulatorDisplayV1(val widthPx: Int, val heightPx: Int, val round: Boolean)

internal fun SimulatorSessions.Session.status(
  now: Long,
  queueAhead: Int? = null,
): SimulatorSessionStatusV1 {
  val launch = timeline
  val phase = launch.phase()
  val progress = if (stage == SimulatorStage.QUEUED || stage.booting) launch.progress(now) else null
  // Past the runtime's own start, the simulator's phase says more than "starting".
  val bootLabel =
    phase.label.takeIf {
      phase.ordinal >= SimulatorBootPhase.JVM.ordinal && phase != SimulatorBootPhase.LIVE
    }
  return SimulatorSessionStatusV1(
    sessionId = id,
    appId = appId,
    mode = mode.id,
    tier = tier.id,
    version = version,
    devices = devices.map { it.id },
    stage = stage.id,
    step = stage.step,
    label =
      when (stage) {
        SimulatorStage.QUEUED ->
          when (queueAhead) {
            null,
            0 ->
              if (resuming) "Waking up (next in line)"
              else "Waiting for a free simulator (next in line)"
            else -> "Waiting for a free simulator ($queueAhead ahead)"
          }
        SimulatorStage.STARTING ->
          bootLabel ?: if (resuming) "Waking the app" else "Starting the simulator"
        SimulatorStage.CONVERTING -> bootLabel ?: "Converting the app (first launch of this build)"
        SimulatorStage.BOOTING ->
          bootLabel
            ?: if (devices.size > 1) "Booting the phone and the watch"
            else "Booting the ${devices.firstOrNull()?.id ?: mode.id}"
        SimulatorStage.LIVE -> "Live"
        SimulatorStage.PAUSED -> "Paused while idle; touch to resume"
        SimulatorStage.HIBERNATED -> "Asleep; touch to wake it where it was"
        SimulatorStage.FAILED -> failureReason ?: "Failed"
        SimulatorStage.CLOSED -> "Ended"
      },
    elapsedMillis = now - createdAtMillis,
    remainingMillis = (deadlineMillis - now).coerceAtLeast(0),
    queueAhead = queueAhead,
    code = failureCode,
    reason = failureReason,
    diagnostics =
      diagnostics.takeIf { tier == SimulatorControlPolicy.Tier.OPERATOR && it.isNotEmpty() },
    displays =
      displays
        .mapKeys { it.key.id }
        .mapValues { SimulatorDisplayV1(it.value.widthPx, it.value.heightPx, it.value.round) },
    rssMb = rssMb,
    cpuPercent = cpuPercent?.let { Math.round(it * 10) / 10.0 },
    pauses = pauses.get(),
    hibernations = hibernations.get(),
    deviceStates = deviceStates().mapKeys { it.key.id },
    deviceErrors = deviceFailures.mapKeys { it.key.id },
    phase = phase.id,
    progress = progress?.fraction?.let { Math.round(it * 1000) / 1000.0 },
    etaMillis = progress?.remainingMillis,
    launchPhases = launch.phases(now),
    kept = kept,
  )
}

/**
 * Signed, short-lived permission to embed one app: what an embedding site's backend mints with the
 * admin token and puts in its page's iframe URL. `base64url(payload).base64url(HMAC-SHA256)`,
 * payload `{"a":appId,"e":expiresAtSeconds,"n":nonce}`.
 */
class SimulatorEmbedTokens(
  private val key: ByteArray,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  fun mint(appId: String, ttlSeconds: Long): String {
    val exp = clock() / 1000 + ttlSeconds.coerceIn(60, MAX_TTL_SECONDS)
    val payload =
      JsonObject(
          mapOf(
            "a" to JsonPrimitive(appId),
            "e" to JsonPrimitive(exp),
            "n" to JsonPrimitive(SimulatorSessions.token(9)),
          ),
        )
        .toString()
        .toByteArray()
    return "${B64.encodeToString(payload)}.${B64.encodeToString(mac(payload))}"
  }

  fun verify(token: String?, appId: String): Boolean {
    if (token == null || token.length > 512) return false
    val parts = token.split('.')
    if (parts.size != 2) return false
    val payload = runCatching { B64D.decode(parts[0]) }.getOrNull() ?: return false
    val sig = runCatching { B64D.decode(parts[1]) }.getOrNull() ?: return false
    if (!MessageDigest.isEqual(mac(payload), sig)) return false
    val obj =
      runCatching {
        kotlinx.serialization.json.Json.parseToJsonElement(payload.decodeToString()).jsonObject
      }
        .getOrNull() ?: return false
    val app = (obj["a"] as? JsonPrimitive)?.contentOrNull
    val exp = (obj["e"] as? JsonPrimitive)?.contentOrNull?.toLongOrNull() ?: return false
    return app == appId && exp > clock() / 1000
  }

  private fun mac(payload: ByteArray): ByteArray =
    javax.crypto.Mac.getInstance("HmacSHA256")
      .apply { init(javax.crypto.spec.SecretKeySpec(key, "HmacSHA256")) }
      .doFinal(payload)

  companion object {
    const val MAX_TTL_SECONDS = 3_600L
    private val B64 = Base64.getUrlEncoder().withoutPadding()
    private val B64D = Base64.getUrlDecoder()

    fun fromFile(file: File): SimulatorEmbedTokens {
      if (!file.isFile) {
        file.parentFile.mkdirs()
        val key = ByteArray(32).also(SecureRandom()::nextBytes)
        val parent = file.parentFile.toPath()
        val temp =
          try {
            java.nio.file.Files.createTempFile(
              parent,
              ".${file.name}.",
              ".tmp",
              java.nio.file.attribute.PosixFilePermissions.asFileAttribute(
                java.nio.file.attribute.PosixFilePermissions.fromString("rw-------"),
              ),
            )
          } catch (_: UnsupportedOperationException) {
            java.nio.file.Files.createTempFile(parent, ".${file.name}.", ".tmp")
          }
        try {
          java.nio.file.Files.write(temp, key)
          try {
            java.nio.file.Files.move(
              temp,
              file.toPath(),
              java.nio.file.StandardCopyOption.REPLACE_EXISTING,
              java.nio.file.StandardCopyOption.ATOMIC_MOVE,
            )
          } catch (_: java.nio.file.AtomicMoveNotSupportedException) {
            java.nio.file.Files.move(
              temp,
              file.toPath(),
              java.nio.file.StandardCopyOption.REPLACE_EXISTING,
            )
          }
        } catch (e: Exception) {
          runCatching { java.nio.file.Files.deleteIfExists(temp) }
          throw e
        }
      }
      return SimulatorEmbedTokens(file.readBytes())
    }
  }
}

/**
 * [lines] cut to [max], in their order: the header lines (how it ended), the last few lines, the
 * newest lines that are not stack frames (what was thrown, each `Caused by:`, log lines before it),
 * and as many of the newest frames as still fit. Keeping only the newest lines kept a long trace's
 * frames and dropped the exception itself.
 */
internal fun condenseDiagnostics(lines: List<String>, max: Int): List<String> {
  if (lines.size <= max) return lines
  val keep = BooleanArray(lines.size)
  var kept = 0
  val mark = { i: Int ->
    if (!keep[i] && kept < max) {
      keep[i] = true
      kept++
    }
  }
  for (i in 0 until minOf(2, lines.size)) mark(i)
  // The last lines it wrote, then the newest lines that are not frames, then the newest frames.
  for (i in lines.indices.reversed().take(3)) mark(i)
  for (i in lines.indices.reversed()) if (!isStackFrame(lines[i])) mark(i)
  for (i in lines.indices.reversed()) mark(i)
  return lines.filterIndexed { i, _ -> keep[i] }
}

/** A stack frame, or a cause's `... n more`; a paired session's lines start `[device] `. */
private fun isStackFrame(line: String): Boolean {
  val body = if (line.startsWith("[")) line.substringAfter("] ", line) else line
  val trimmed = body.trimStart()
  return trimmed.length < body.length &&
    (trimmed.startsWith("at ") || trimmed.startsWith("... ") || trimmed == "…")
}
