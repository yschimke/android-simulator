package ee.schimke.composeai.simulator.service

import ee.schimke.composeai.rcplayer.editstream.RcStreamMessage
import ee.schimke.composeai.simulator.displaylist.rc.DisplayListImages
import ee.schimke.composeai.simulator.launch.AppSimulatorLauncher
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.server.application.ApplicationCall
import io.ktor.server.request.receiveStream
import io.ktor.server.response.respond
import io.ktor.server.response.respondBytes
import io.ktor.server.response.respondFile
import io.ktor.server.response.respondText
import io.ktor.server.routing.Route
import io.ktor.server.routing.delete
import io.ktor.server.routing.get
import io.ktor.server.routing.post
import io.ktor.server.routing.put
import io.ktor.server.websocket.DefaultWebSocketServerSession
import io.ktor.server.websocket.webSocket
import io.ktor.websocket.CloseReason
import io.ktor.websocket.Frame
import io.ktor.websocket.close
import io.ktor.websocket.readText
import java.io.IOException
import java.io.InputStream
import java.nio.ByteBuffer
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.doubleOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/** The simulator surface a host wires in ([installSimulatorRoutes]). */
class ServeSimulator(
  val registry: SimulatorAppRegistry,
  val sessions: SimulatorSessions,
  val embedTokens: SimulatorEmbedTokens,
  /** Keeps apps with a [SimulatorReleaseSource] on their releases; null where nothing does. */
  val releases: SimulatorReleaseSync? = null,
  /** Ephemeral PR builds registry; null when build publishing is not wired. */
  val builds: SimulatorBuildRegistry? = null,
  /** Each app's startup screen for the index; null where none are kept. */
  val startupShots: SimulatorStartupShots? = null,
  /** Boots apps with no startup screen yet while the host is idle; null where nothing does. */
  val startupShotFiller: SimulatorStartupShotFiller? = null,
  /** Guest access and its switch; null where there are no guests. */
  val guests: SimulatorGuests? = null,
  /** Sessions moving between the web viewer and the desktop window, by one-time code. */
  val handoffs: SimulatorHandoffs = SimulatorHandoffs(),
  /** The adb sessions people have allowed and not started yet. */
  val adbApprovals: SimulatorAdbApprovals = SimulatorAdbApprovals(),
  /** Embed starts each client address may make per [embedWindowMillis]. */
  internal val embedStartsPerWindow: Int = 6,
  internal val embedWindowMillis: Long = 10 * 60_000L,
  /** The largest APK an operator may upload: [SimulatorAppRegistry.MAX_APK_BYTES], but in tests. */
  internal val maxApkBytes: Long = SimulatorAppRegistry.MAX_APK_BYTES,
  private val clock: () -> Long = System::currentTimeMillis,
) : AutoCloseable {
  private val embedStarts = ConcurrentHashMap<String, ArrayDeque<Long>>()
  @Volatile private var prunedAtMillis = 0L

  /** Addresses tracked now: only those with a start inside the window, once pruned. */
  internal val trackedAddresses: Int
    get() = embedStarts.size

  /**
   * Whether [address] may start another embedded session now; counts it when it may. Each address's
   * starts change atomically ([ConcurrentHashMap.compute]); at most once a minute every address
   * with no start left inside the window is dropped, so memory and the pruning work are bounded by
   * the addresses active within the window, however many have come and gone.
   */
  /**
   * After a guest's start ([guest] null for anyone else): a start refused after all (the guests are
   * all busy, say) is given back; a session started just as guests were switched off is ended, so a
   * request that read the guest's cookie before the switch cannot outlive it.
   */
  internal fun settleGuestStart(guest: SimSignedIn?, started: SimulatorSessions.Started) {
    if (guest == null) return
    when (started) {
      is SimulatorSessions.Started.Ok ->
        if (guests?.enabled != true) {
          sessions.close(started.session.id, "guest access was switched off")
        }
      else -> guests?.refund(guest.login)
    }
  }

  internal fun admitEmbedStart(address: String): Boolean {
    val now = clock()
    var admitted = false
    embedStarts.compute(address) { _, old ->
      val starts = old ?: ArrayDeque()
      while (starts.isNotEmpty() && now - starts.first() > embedWindowMillis) starts.removeFirst()
      if (starts.size < embedStartsPerWindow) {
        starts.addLast(now)
        admitted = true
      }
      starts
    }
    if (now - prunedAtMillis > PRUNE_INTERVAL_MILLIS) {
      prunedAtMillis = now
      for (key in embedStarts.keys) {
        embedStarts.computeIfPresent(key) { _, starts ->
          while (starts.isNotEmpty() && now - starts.first() > embedWindowMillis) starts
            .removeFirst()
          starts.takeIf { it.isNotEmpty() }
        }
      }
    }
    return admitted
  }

  override fun close() {
    startupShotFiller?.close()
    builds?.close()
    releases?.close()
    sessions.close()
    startupShots?.close()
    sessions.runtime.close()
  }

  private companion object {
    const val PRUNE_INTERVAL_MILLIS = 60_000L
  }
}

internal const val SIMULATOR_API = "/api/simulator/v1"
internal const val SIMULATOR_SECRET_HEADER = "X-Simulator-Session-Secret"

/** What an agent sharing a session calls itself, for the person to see. */
internal const val SIMULATOR_AGENT_NAME_HEADER = "X-Simulator-Agent-Name"

/** A downloaded APK's SHA-256 (hex), package and release, for the client to check and name it. */
internal const val SIMULATOR_APK_SHA256_HEADER = "X-Simulator-Apk-Sha256"
internal const val SIMULATOR_APK_PACKAGE_HEADER = "X-Simulator-Apk-Package"
internal const val SIMULATOR_APK_VERSION_HEADER = "X-Simulator-Apk-Version"

/** The operator's token, on every `/admin/simulator/…` route. */
internal const val SIMULATOR_ADMIN_HEADER = "X-Simulator-Admin-Token"

/** The 503 code a start answers with while the simulator is switched off. */
internal const val SIMULATOR_DISABLED = "simulator_disabled"

@Serializable
internal data class SimulatorStartRequestV1(
  val mode: String? = null,
  /** One of the app's releases, by tag; absent for its newest (or its uploaded APKs). */
  val version: String? = null,
  /** An embed's signed token ([SimulatorEmbedTokens]); absent for this server's own page. */
  val embedToken: String? = null,
  /** True when the request comes from `/simulator/embed/…`, so an anonymous embed is admitted. */
  val embed: Boolean = false,
  /**
   * The devices to run, each with its display and API level, and whether it starts now or waits to
   * be started ([SimulatorStartDeviceV1.start]). With no [mode], the devices name it.
   */
  val devices: List<SimulatorStartDeviceV1> = emptyList(),
  /**
   * A PR build's session only: the deep link to open once it is live ([SimulatorStartLink]),
   * instead of the one the build was published with. A registered app's session ignores it.
   */
  val start: String? = null,
  /**
   * A handoff code ([SimulatorHandoffs]) of the resume kind: the session starts from the state it
   * carries (the app's data, its screen, its display settings), as the desktop window left it.
   */
  val resume: String? = null,
  /**
   * Run the app as an adb device ([SimulatorAppConfig.adb]), for `…/sessions/{id}/adb`: with an
   * [adbApproval] only, which says whose session it is.
   */
  val adb: Boolean = false,
  val adbApproval: SimulatorAdbApprovalV1? = null,
)

/** One session's approval ([SimulatorAdbApprovals]): the browser's code, and what answers it. */
@Serializable internal data class SimulatorAdbApprovalV1(val code: String, val verifier: String)

/** `POST …/sessions/{id}/handoff`: continue this session elsewhere. */
@Serializable
internal data class SimulatorHandoffRequestV1(
  /** `stream`: the same session, driven from the desktop; `resume`: its state, to run there. */
  val kind: String = "stream",
)

/** A handoff made: open the other side with [code] within [expiresAtEpochMillis]. */
@Serializable
internal data class SimulatorHandoffV1(
  val schema: String = "compose-preview/simulator-handoff/v1",
  val code: String,
  val kind: String,
  val appId: String,
  val expiresAtEpochMillis: Long,
)

/** One device's state as it moves: any field may be absent. */
@Serializable
internal data class SimulatorHandedOverDeviceV1(
  val device: String,
  /** The top activity's class. */
  val activity: String? = null,
  /** Its saved instance state, as the simulator's `savedState` encodes it. */
  val savedState: String? = null,
  val night: Boolean? = null,
  val fontScale: Double? = null,
  /** The app's data, an `AppDataArchive` zip, base64. */
  val data: String? = null,
)

/**
 * A handoff redeemed (`POST …/handoffs/{code}`), or sent to the server to be (`POST
 * …/apps/{appId}/handoffs`, [kind] `resume`): a stream's [session], or a resume's [devices].
 */
@Serializable
internal data class SimulatorHandoffRedeemedV1(
  val schema: String = "compose-preview/simulator-handoff-redeemed/v1",
  val kind: String,
  val appId: String,
  val mode: String? = null,
  val version: String? = null,
  val session: SimulatorStartedV1? = null,
  val devices: List<SimulatorHandedOverDeviceV1> = emptyList(),
)

@Serializable
internal data class SimulatorStartDeviceV1(
  val device: String,
  /** A [SimulatorDeviceProfile.id] of this device; absent for its default. */
  val profile: String? = null,
  /** An API level the server offers; absent for its default. */
  val sdk: Int? = null,
  /** False: the device is set up and paired, but boots only when asked (`…/devices/{d}/start`). */
  val start: Boolean = true,
)

/** A deferred device's display and API level, chosen as it starts. */
@Serializable
internal data class SimulatorDeviceSetupV1(val profile: String? = null, val sdk: Int? = null)

/** What a start request's [SimulatorStartRequestV1.devices] ask for. */
internal data class SimulatorStartDevices(
  val mode: SimulatorMode?,
  val setups: Map<SimulatorDevice, SimulatorDeviceSetup>,
  val deferred: Set<SimulatorDevice>,
)

/** [request]'s devices, or why they are not valid (a bad request). */
internal fun startDevices(request: SimulatorStartRequestV1): Result<SimulatorStartDevices> =
  runCatching {
    val devices =
      request.devices.map {
        requireNotNull(SimulatorDevice.of(it.device)) { "unknown device ${it.device}" } to it
      }
    require(devices.map { it.first }.toSet().size == devices.size) { "a device is named twice" }
    val named = devices.map { it.first }.toSet()
    val mode =
      if (named.isEmpty()) null
      else
        requireNotNull(SimulatorMode.entries.firstOrNull { it.devices.toSet() == named }) {
          "no mode runs ${named.map { it.id }}"
        }
    request.mode?.let { wanted ->
      require(mode == null || mode.id == wanted) { "mode $wanted is not the devices named" }
    }
    SimulatorStartDevices(
      mode = mode,
      setups =
        devices
          .filter { (_, d) -> d.profile != null || d.sdk != null }
          .associate { (device, d) -> device to SimulatorDeviceSetup(d.profile, d.sdk) },
      deferred = devices.filter { (_, d) -> !d.start }.map { it.first }.toSet(),
    )
  }

@Serializable
internal data class SimulatorStartedV1(
  val schema: String = "compose-preview/simulator-session-started/v1",
  val sessionId: String,
  /**
   * The session's capability: send it as `?secret=` on the socket, or [SIMULATOR_SECRET_HEADER].
   */
  val secret: String,
  val appId: String,
  val mode: String,
  val devices: List<String>,
  val tier: String,
  val socketPath: String,
  val statusPath: String,
  val commandPath: String,
  val screenshotPath: String,
  val expiresAtEpochMillis: Long,
  /** The release the session runs; absent for an uploaded APK. */
  val version: String? = null,
  /** Devices set up but waiting to be started: `POST {statusPath}/devices/{device}/start`. */
  val pending: List<String> = emptyList(),
  /** Set when it is an adb device: where its transport is, a WebSocket. */
  val adbPath: String? = null,
)

/** What a visitor may know about an app: nothing about its files. */
@Serializable
internal data class SimulatorAppSummaryV1(
  val appId: String,
  val label: String,
  val description: String? = null,
  val modes: List<String>,
  val packages: Map<String, String>,
  val embeddable: Boolean,
  /** The release a session runs unless it asks for another; absent for an uploaded APK. */
  val version: String? = null,
  /** The releases a session can ask for, newest first; empty for an uploaded APK. */
  val versions: List<String> = emptyList(),
  /** The GitHub repository (`owner/repo`) the app comes from, if known; the index groups by it. */
  val repository: String? = null,
  /** Whether this caller may download its APKs ([SimulatorAppConfig.download]). */
  val downloadable: Boolean = false,
  /** The live pull request builds of it this caller may list, newest first: the version menu's. */
  val builds: List<SimulatorAppBuildV1> = emptyList(),
  /**
   * The UI frameworks its APKs are built with ([SimulatorAppRegistry.frameworkOf]: `compose`,
   * `views`, `flutter`, `react-native`, `unity`, `watch-face`), what the index's platform filter
   * matches.
   */
  val frameworks: List<String> = emptyList(),
  /**
   * Its startup screens ([SimulatorStartupShots]), by name (a device's id for its default display,
   * else a display's profile id), each when it was taken: what the viewer shows in a display's
   * frame before it starts, at `/simulator/{appId}/startup/{name}.png`.
   */
  val startupShots: Map<String, Long> = emptyMap(),
)

/** A pull request build of an app, offered beside its releases; its page is [path]. */
@Serializable
internal data class SimulatorAppBuildV1(
  val buildId: String,
  val pr: Int? = null,
  val sha: String? = null,
  val path: String,
  val branch: String? = null,
  val variant: String? = null,
  /** The PR's title when it was published. */
  val title: String? = null,
  val publishedAtEpochMillis: Long? = null,
)

@Serializable
internal data class SimulatorServiceStatusV1(
  val schema: String = "compose-preview/simulator-status/v1",
  val enabled: Boolean,
  val available: Boolean,
  val code: String? = null,
  val reason: String? = null,
  val maxSessions: Int,
  val activeSessions: Int,
)

/**
 * Where the index page sends a visitor to sign in and out; null where sign-in is not configured.
 */
internal data class SimulatorSignIn(
  val startPath: String,
  val logoutPath: String,
  val label: String = "Sign in with GitHub",
)

@Serializable internal data class SimulatorEmbedTokenRequestV1(val ttlSeconds: Long = 900)

@Serializable
internal data class SimulatorEmbedTokenV1(
  val token: String,
  val appId: String,
  val expiresAtEpochMillis: Long,
  /** The iframe's `src`, relative to this server's origin. */
  val embedPath: String,
)

internal val SIM_JSON = Json {
  ignoreUnknownKeys = true
  encodeDefaults = true
  explicitNulls = false
}

/**
 * An app's config: its fixture's [SimulatorFixture.MAX_BYTES], its responders'
 * [SimulatorResponders.MAX_BYTES], and room for the rest.
 */
private const val MAX_CONFIG_BYTES = 2 * SimulatorFixture.MAX_BYTES + SimulatorResponders.MAX_BYTES
private const val MAX_COMMAND_BYTES = 6 * 1024 * 1024

/**
 * The simulator's routes. Who may do what:
 *
 * |Route                                                                                    |Who                                                                                                                                    |
 * |-----------------------------------------------------------------------------------------|---------------------------------------------------------------------------------------------------------------------------------------|
 * |`/admin/simulator/…` (register APKs, configure, mint embed tokens, list and end sessions)|the operator token                                                                                                                     |
 * |`GET /api/simulator/v1/status`, `GET …/apps`                                             |anyone; apps listed are the ones the caller could start                                                                                |
 * |`GET`, `POST /auth/adb`                                                                  |an account the app's `adbUsers` names, just signed in in this browser: approves one adb session                                        |
 * |`POST …/apps/{appId}/sessions`                                                           |the operator; a signed-in account for an app whose `access` is `signed-in`; an embed with a valid token, or of an `anonymous` embed app|
 * |`…/sessions/{id}` status, commands, scenario, screenshot, socket, `DELETE`               |the session's secret, which only its starter holds                                                                                     |
 * |the same but `DELETE`, `POST …/handoff` and `…/agent`                                    |an agent, by the token of the link the starter made (`POST …/agent`), until they stop sharing (`DELETE …/agent`)                       |
 *
 * [isOperator] checks the admin token; [signedInActor] names the signed-in account, or null;
 * [clientAddress] keys embed rate limits; [enabled] is `features.simulator`. `GET /` lists the apps
 * the caller could start, each linked to its page, with [signIn]'s way in and out.
 */
internal fun Route.installSimulatorRoutes(
  simulator: ServeSimulator,
  isOperator: (ApplicationCall) -> Boolean,
  signedInActor: suspend (ApplicationCall) -> String?,
  clientAddress: (ApplicationCall) -> String = { it.request.local.remoteAddress },
  enabled: Boolean = true,
  page: (title: String, body: String) -> String = ::simulatorPlainPage,
  signIn: SimulatorSignIn? = null,
  /** Who approves adb sessions; null where nobody can, and there is then no adb. */
  adbSignIn: SimulatorAdbSignIn? = null,
  /**
   * The signed-in account and whether it is a guest ([SimulatorGuests]: fewer, shorter sessions),
   * read once, so a request cannot see a guest's login and then, with guests switched off between
   * two reads, be taken for a member. Defaults to [signedInActor], with no guests.
   */
  signedInAccount: suspend (ApplicationCall) -> SimSignedIn? = { call ->
    signedInActor(call)?.let { SimSignedIn(it.substringAfter(':')) }
  },
) {
  val registry = simulator.registry
  val sessions = simulator.sessions
  if (enabled && adbSignIn != null) {
    installSimulatorAdbApproval(registry, simulator.adbApprovals, adbSignIn)
  }

  suspend fun ApplicationCall.json(status: HttpStatusCode, text: String) {
    response.headers.append(HttpHeaders.CacheControl, "no-store")
    respondText(text, ContentType.Application.Json, status)
  }

  suspend fun ApplicationCall.problem(status: HttpStatusCode, code: String, reason: String) =
    json(
      status,
      buildJsonObject {
        put("code", code)
        put("reason", reason)
      }
        .toString(),
    )

  suspend fun ApplicationCall.registryResult(result: SimulatorAppRegistry.Result) =
    when (result) {
      is SimulatorAppRegistry.Result.Ok ->
        json(HttpStatusCode.OK, SIM_JSON.encodeToString(SimulatorAppV1.serializer(), result.app))
      is SimulatorAppRegistry.Result.Invalid ->
        problem(HttpStatusCode.BadRequest, "simulator_app_invalid", result.reason)
      SimulatorAppRegistry.Result.NotFound ->
        problem(HttpStatusCode.NotFound, "simulator_app_unknown", "no such app")
    }

  /** Operator routes answer 404 to anyone else, as every `/admin` surface here does. */
  suspend fun ApplicationCall.rejectNonOperator(): Boolean {
    if (isOperator(this)) return false
    respondText("not found", status = HttpStatusCode.NotFound)
    return true
  }

  fun ApplicationCall.device(): SimulatorDevice? = SimulatorDevice.of(parameters["device"])

  fun startedOf(s: SimulatorSessions.Session) =
    SimulatorStartedV1(
      sessionId = s.id,
      secret = s.secret,
      appId = s.appId,
      mode = s.mode.id,
      devices = s.devices.map { it.id },
      tier = s.tier.id,
      socketPath = "$SIMULATOR_API/sessions/${s.id}/ws",
      statusPath = "$SIMULATOR_API/sessions/${s.id}",
      commandPath = "$SIMULATOR_API/sessions/${s.id}/commands",
      screenshotPath = "$SIMULATOR_API/sessions/${s.id}/screenshot",
      expiresAtEpochMillis = s.deadlineMillis,
      version = s.version,
      pending = s.launch.deferred.map { it.id },
      adbPath = if (s.adb) "$SIMULATOR_API/sessions/${s.id}/adb" else null,
    )

  fun HandedOver.wire(device: SimulatorDevice) =
    SimulatorHandedOverDeviceV1(
      device = device.id,
      activity = activity,
      savedState = savedState,
      night = night,
      fontScale = fontScale,
      data = data?.let { java.util.Base64.getEncoder().encodeToString(it) },
    )

  // --- Operator: the registry ---------------------------------------------------------------

  get("/admin/simulator/apps") {
    if (call.rejectNonOperator()) return@get
    val apps = withContext(Dispatchers.IO) { registry.list() }
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(
        kotlinx.serialization.builtins.ListSerializer(SimulatorAppV1.serializer()),
        apps,
      ),
    )
  }
  get("/admin/simulator/apps/{appId}") {
    if (call.rejectNonOperator()) return@get
    val app = withContext(Dispatchers.IO) { registry.get(call.parameters["appId"].orEmpty()) }
    if (app == null) call.problem(HttpStatusCode.NotFound, "simulator_app_unknown", "no such app")
    else call.json(HttpStatusCode.OK, SIM_JSON.encodeToString(SimulatorAppV1.serializer(), app))
  }
  put("/admin/simulator/apps/{appId}") {
    if (call.rejectNonOperator()) return@put
    val body =
      withContext(Dispatchers.IO) {
        call.receiveStream().use { readCapped(it, MAX_CONFIG_BYTES.toLong()) }
      }
        ?: return@put call.problem(
          HttpStatusCode.PayloadTooLarge,
          "simulator_config_too_large",
          "config too large",
        )
    val config = runCatching {
      SIM_JSON.decodeFromString(
        SimulatorAppConfig.serializer(),
        body.decodeToString().ifBlank { "{}" },
      )
    }
      .getOrElse {
        return@put call.problem(
          HttpStatusCode.BadRequest,
          "simulator_app_invalid",
          "invalid config: ${it.message}",
        )
      }
    val appId = call.parameters["appId"].orEmpty()
    val result = withContext(Dispatchers.IO) { registry.putConfig(appId, config) }
    if (result is SimulatorAppRegistry.Result.Ok) {
      // Its releases arrive on their own, soon. The registry forgot those of a source it no longer
      // names; without one it keeps running the APKs it has.
      if (config.release != null) simulator.releases?.request(appId)
    }
    call.registryResult(result)
  }
  // Fetch the app's releases now and answer with what that did: the way to see why none arrived.
  post("/admin/simulator/apps/{appId}/release/sync") {
    if (call.rejectNonOperator()) return@post
    val appId = call.parameters["appId"].orEmpty()
    val app = withContext(Dispatchers.IO) { registry.get(appId) }
    if (app == null) {
      return@post call.problem(HttpStatusCode.NotFound, "simulator_app_unknown", "no such app")
    }
    val releases = simulator.releases
    if (app.config.release == null || releases == null) {
      return@post call.problem(
        HttpStatusCode.BadRequest,
        "simulator_release_source_missing",
        if (releases == null) "this server fetches no releases"
        else "$appId has no release source; set its config's release",
      )
    }
    val outcome = withContext(Dispatchers.IO) { releases.sync(appId) }
    if (!outcome.ok) {
      return@post call.problem(
        HttpStatusCode.BadGateway,
        "simulator_release_sync_failed",
        outcome.message ?: "the releases could not be fetched",
      )
    }
    call.registryResult(
      withContext(Dispatchers.IO) { registry.get(appId) }
        ?.let { SimulatorAppRegistry.Result.Ok(it) } ?: SimulatorAppRegistry.Result.NotFound,
    )
  }
  delete("/admin/simulator/apps/{appId}") {
    if (call.rejectNonOperator()) return@delete
    val appId = call.parameters["appId"].orEmpty()
    sessions.all().filter { it.appId == appId }.forEach { sessions.close(it.id, "app deleted") }
    call.registryResult(withContext(Dispatchers.IO) { registry.delete(appId) })
  }
  put("/admin/simulator/apps/{appId}/apks/{device}") {
    if (call.rejectNonOperator()) return@put
    val device =
      call.device()
        ?: return@put call.problem(
          HttpStatusCode.BadRequest,
          "simulator_device_unknown",
          "device is phone or watch",
        )
    // The body goes to disk as it arrives, never whole into this process's heap: an APK can be
    // most of it. The registry takes the file, or it is deleted here, before the answer: a client
    // that has its answer finds nothing staged.
    val apk = withContext(Dispatchers.IO) { registry.stagingFile() }
    val installed =
      try {
        val fits =
          withContext(Dispatchers.IO) {
            call.receiveStream().use { copyCapped(it, apk, simulator.maxApkBytes) }
          }
        if (fits) {
          withContext(Dispatchers.IO) {
            registry.installApk(call.parameters["appId"].orEmpty(), device, apk)
          }
        } else {
          null
        }
      } finally {
        withContext(NonCancellable + Dispatchers.IO) { apk.delete() }
      }
    if (installed == null) {
      return@put call.problem(
        HttpStatusCode.PayloadTooLarge,
        "simulator_apk_too_large",
        "an APK may be at most ${simulator.maxApkBytes / (1024 * 1024)} MB",
      )
    }
    call.registryResult(installed)
  }
  delete("/admin/simulator/apps/{appId}/apks/{device}") {
    if (call.rejectNonOperator()) return@delete
    val device =
      call.device()
        ?: return@delete call.problem(
          HttpStatusCode.BadRequest,
          "simulator_device_unknown",
          "device is phone or watch",
        )
    call.registryResult(
      withContext(Dispatchers.IO) {
        registry.removeApk(call.parameters["appId"].orEmpty(), device)
      },
    )
  }
  post("/admin/simulator/apps/{appId}/embed-tokens") {
    if (call.rejectNonOperator()) return@post
    val appId = call.parameters["appId"].orEmpty()
    val app =
      registry.get(appId)
        ?: return@post call.problem(HttpStatusCode.NotFound, "simulator_app_unknown", "no such app")
    if (!app.config.embed.enabled) {
      return@post call.problem(
        HttpStatusCode.Conflict,
        "simulator_embed_disabled",
        "$appId is not embeddable; set embed.enabled and embed.origins first",
      )
    }
    val body =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCapped(it, 4096) } }
        ?: ByteArray(0)
    val request = runCatching {
      SIM_JSON.decodeFromString(
        SimulatorEmbedTokenRequestV1.serializer(),
        body.decodeToString().ifBlank { "{}" },
      )
    }
      .getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_token_invalid",
          "${it.message}",
        )
      }
    val ttl = request.ttlSeconds.coerceIn(60, SimulatorEmbedTokens.MAX_TTL_SECONDS)
    val token = simulator.embedTokens.mint(appId, ttl)
    call.json(
      HttpStatusCode.Created,
      SIM_JSON.encodeToString(
        SimulatorEmbedTokenV1.serializer(),
        SimulatorEmbedTokenV1(
          token = token,
          appId = appId,
          expiresAtEpochMillis = System.currentTimeMillis() + ttl * 1000,
          embedPath = "/simulator/embed/$appId?token=$token",
        ),
      ),
    )
  }
  get("/admin/simulator/sessions") {
    if (call.rejectNonOperator()) return@get
    val now = sessions.now()
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(
        kotlinx.serialization.builtins.ListSerializer(SimulatorSessionStatusV1.serializer()),
        sessions.all().map { it.status(now, sessions.queuePosition(it)) },
      ),
    )
  }
  // Recent launches' phases, newest first (`?appId=` for one app's, `?limit=`), and what each
  // app's phases are now expected to take. The full history is the state dir's launch log.
  get("/admin/simulator/launches") {
    if (call.rejectNonOperator()) return@get
    val appId = call.request.queryParameters["appId"]
    val limit = call.request.queryParameters["limit"]?.toIntOrNull()?.coerceIn(1, 200) ?: 200
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(
        SimulatorLaunchesV1.serializer(),
        sessions.timings.snapshot(appId, limit),
      ),
    )
  }
  get("/admin/simulator/capacity") {
    if (call.rejectNonOperator()) return@get
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(SimulatorCapacityV1.serializer(), sessions.capacityStatus()),
    )
  }
  // Guest access: what it is, and the operator's switch. Off ends every guest session at once and
  // signs every guest out; it stays off across restarts until switched on again.
  suspend fun ApplicationCall.guestsStatus() {
    val g = simulator.guests
    val policy = g?.policy
    json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(
        SimulatorGuestsV1.serializer(),
        SimulatorGuestsV1(
          configured = policy != null,
          enabled = g?.enabled == true,
          maxUsers = policy?.maxUsers,
          sessionMinutes = policy?.sessionMinutes,
          startsPerHour = policy?.startsPerHour,
          minAccountAgeDays = policy?.minAccountAgeDays,
          activeUsers = sessions.activeGuests(),
        ),
      ),
    )
  }
  get("/admin/simulator/guests") {
    if (call.rejectNonOperator()) return@get
    call.guestsStatus()
  }
  put("/admin/simulator/guests") {
    if (call.rejectNonOperator()) return@put
    val body = withContext(Dispatchers.IO) { call.receiveStream().use { readCapped(it, 1024) } }
    val request =
      body?.let {
        runCatching {
          SIM_JSON.decodeFromString(SimulatorGuestsRequestV1.serializer(), it.decodeToString())
        }
          .getOrNull()
      }
        ?: return@put call.problem(
          HttpStatusCode.BadRequest,
          "simulator_request_invalid",
          "the body is {\"enabled\": true|false}",
        )
    val guests = simulator.guests
    if (guests?.policy == null) {
      return@put call.problem(
        HttpStatusCode.Conflict,
        "simulator_guests_unconfigured",
        "guests are off in this server's configuration (SIM_GUESTS)",
      )
    }
    guests.setEnabled(request.enabled)
    if (!request.enabled) {
      withContext(Dispatchers.IO) { sessions.closeGuests("guest access was switched off") }
    }
    call.guestsStatus()
  }
  delete("/admin/simulator/sessions/{sessionId}") {
    if (call.rejectNonOperator()) return@delete
    val id = call.parameters["sessionId"].orEmpty()
    if (sessions.get(id) == null)
      return@delete call.problem(
        HttpStatusCode.NotFound,
        "simulator_session_unknown",
        "no such session",
      )
    sessions.close(id, "ended by the operator")
    call.respondText("", status = HttpStatusCode.NoContent)
  }

  // --- Anyone: what is offered ---------------------------------------------------------------

  fun serviceStatus(): SimulatorServiceStatusV1 {
    val availability = if (enabled) sessions.runtime.availability() else null
    val unavailable = availability as? SimulatorRuntime.Availability.Unavailable
    return SimulatorServiceStatusV1(
      enabled = enabled,
      available = availability == SimulatorRuntime.Availability.Ready,
      code = if (!enabled) SIMULATOR_DISABLED else unavailable?.code,
      reason = if (!enabled) "this server does not run the simulator" else unavailable?.reason,
      maxSessions = sessions.maxSessions,
      activeSessions = sessions.all().count { it.stage.holdsMemory },
    )
  }

  get("$SIMULATOR_API/status") {
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(SimulatorServiceStatusV1.serializer(), serviceStatus()),
    )
  }

  // The whole service's health, for a person (`/status`) and a monitor (`/status.json`), like the
  // preview server's: nothing in it names an app, a session or a visitor.
  suspend fun status(): SimulatorStatusV1 {
    val simulatorStatus = withContext(Dispatchers.IO) { serviceStatus() }
    val live = sessions.all().filterNot { it.stage.ended }
    return SimulatorStatusV1(
      version = SimulatorServiceInfo.version,
      status =
        when {
          !simulatorStatus.enabled -> "disabled"
          simulatorStatus.available -> "ok"
          else -> "degraded"
        },
      uptimeSeconds = SimulatorServiceInfo.uptimeSeconds,
      simulator = simulatorStatus,
      sessions =
        SimulatorStage.entries
          .associate { stage -> stage.id to live.count { it.stage == stage } }
          .filterValues { it > 0 },
      sdks = if (enabled) withContext(Dispatchers.IO) { sessions.runtime.sdks() } else emptyList(),
      jvm = SimulatorJvmStatusV1.now(),
      runtime =
        if (enabled) withContext(Dispatchers.IO) { sessions.runtime.runtimeStatus() } else null,
      recentLaunches = sessions.recentLaunches(),
    )
  }

  get("/status.json") {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.json(HttpStatusCode.OK, SIM_JSON.encodeToString(SimulatorStatusV1.serializer(), status()))
  }

  get("/status") {
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.respondText(
      page("Server status", simulatorStatusBody(status())),
      ContentType.Text.Html,
    )
  }

  get("/version") { call.respondText(SimulatorServiceInfo.version + "\n", ContentType.Text.Plain) }

  /** The apps the operator, or a signed-in caller ([signedIn]), could start. */
  suspend fun startable(operator: Boolean, signedIn: Boolean): List<SimulatorAppV1> =
    withContext(Dispatchers.IO) { registry.list() }
      .filter { it.modes.isNotEmpty() }
      .filter { operator || (signedIn && it.config.access == SimulatorAppConfig.ACCESS_SIGNED_IN) }

  /**
   * The live pull request builds the operator, or the signed-in [login], may list, and whose page
   * (`/b/{id}`) the browser can then open: that page knows the operator only by the admin header,
   * which a page's navigation does not send, so it admits by the link or by [login] alone.
   */
  suspend fun listableBuilds(operator: Boolean, login: String?): List<SimulatorBuildRecord> {
    val store = simulator.builds
    if (!enabled || store == null || (!operator && login == null)) return emptyList()
    // Builds a newer one replaced (a republish of the same commit, an older push) are only
    // finishing their hour: their own links still open them, but no list offers them.
    return withContext(Dispatchers.IO) {
      store.withoutReplaced(store.listLiveBuilds()).filter {
        store.canList(it, login, operator) && store.canView(it, login, isOperator = false)
      }
    }
  }

  get("$SIMULATOR_API/apps") {
    val operator = isOperator(call)
    val actor = signedInActor(call)
    val apps = startable(operator, signedIn = !operator && actor != null)
    val builds = listableBuilds(operator, login = actor?.substringAfter(':'))
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(
        kotlinx.serialization.builtins.ListSerializer(SimulatorAppSummaryV1.serializer()),
        apps.map { app ->
          summary(
            app,
            operator,
            buildsOf(app, apps, builds),
            simulator.startupShots?.shots(app.appId).orEmpty(),
            registry.frameworks(app),
          )
        },
      ),
    )
  }

  // An app's APK, to run on the caller's own machine: only to whoever could start the app, and,
  // but for the operator, only where the app allows it. Unknown and not allowed look the same.
  get("$SIMULATOR_API/apps/{appId}/apks/{device}") {
    val appId = call.parameters["appId"].orEmpty()
    val device = call.device()
    val version = call.request.queryParameters["version"]
    val operator = isOperator(call)
    val app =
      startable(operator, signedIn = !operator && signedInActor(call) != null).firstOrNull {
        it.appId == appId && (operator || it.config.download)
      }
    val apks =
      when {
        app == null || device == null -> null
        version == null -> app.apks
        else -> withContext(Dispatchers.IO) { registry.version(appId, version) }?.apks
      }
    val meta = apks?.firstOrNull { it.device == device?.id }
    val file = meta?.let {
      withContext(Dispatchers.IO) { registry.apkFile(appId, device!!, version) }
    }
    if (meta == null || file == null) {
      return@get call.problem(
        HttpStatusCode.NotFound,
        "simulator_apk_unknown",
        "no ${device?.id ?: "such"} APK of $appId you can download",
      )
    }
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.response.headers.append(SIMULATOR_APK_SHA256_HEADER, meta.sha256)
    call.response.headers.append(SIMULATOR_APK_PACKAGE_HEADER, meta.packageName)
    meta.version?.let { call.response.headers.append(SIMULATOR_APK_VERSION_HEADER, it) }
    call.response.headers.append(
      HttpHeaders.ContentDisposition,
      "attachment; filename=\"$appId-${device!!.id}${meta.version?.let { "-$it" } ?: ""}.apk\"",
    )
    call.respondFile(file)
  }

  // --- Starting a session ----------------------------------------------------------------------

  post("$SIMULATOR_API/apps/{appId}/sessions") {
    if (!enabled) {
      return@post call.problem(
        HttpStatusCode.ServiceUnavailable,
        SIMULATOR_DISABLED,
        "this server does not run the simulator",
      )
    }
    val appId = call.parameters["appId"].orEmpty()
    val body =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCapped(it, 8192) } }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "simulator_request_too_large",
          "request too large",
        )
    val request = runCatching {
      SIM_JSON.decodeFromString(
        SimulatorStartRequestV1.serializer(),
        body.decodeToString().ifBlank { "{}" },
      )
    }
      .getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_request_invalid",
          "${it.message}",
        )
      }
    val app = withContext(Dispatchers.IO) { registry.get(appId) }
    // Not revealing which apps exist: an app the caller may not start is "unknown".
    val unknown: suspend () -> Unit = {
      call.problem(HttpStatusCode.NotFound, "simulator_app_unknown", "no app $appId you can start")
    }
    if (app == null) return@post unknown()
    val embedded = request.embed || request.embedToken != null
    var guestAccount: SimSignedIn? = null
    val (kind, tier, owner) =
      when {
        // Before every other way in: no credential but an approval starts one, the operator's
        // token included.
        request.adb -> {
          val login =
            request.adbApproval?.let { simulator.adbApprovals.take(it.code, it.verifier, appId) }
              ?: return@post call.problem(
                HttpStatusCode.Forbidden,
                "simulator_adb_approval_required",
                "each adb session is approved in the browser, once and within two minutes: start " +
                  "it with an up-to-date `android-simulator remote adb`",
              )
          Triple(
            SimulatorSessions.Kind.PAGE,
            SimulatorControlPolicy.Tier.VIEWER,
            "github:$login",
          )
        }
        embedded -> {
          val policy = app.config.embed
          val tokenOk = simulator.embedTokens.verify(request.embedToken, appId)
          if (!policy.enabled || !(tokenOk || policy.anonymous)) return@post unknown()
          if (!simulator.admitEmbedStart(clientAddress(call))) {
            call.response.headers.append(HttpHeaders.RetryAfter, "600")
            return@post call.problem(
              HttpStatusCode.TooManyRequests,
              "simulator_rate_limited",
              "too many simulator sessions started from here; try again later",
            )
          }
          Triple(SimulatorSessions.Kind.EMBED, SimulatorControlPolicy.Tier.VIEWER, null)
        }
        isOperator(call) ->
          Triple(SimulatorSessions.Kind.PAGE, SimulatorControlPolicy.Tier.OPERATOR, "operator")
        app.config.access == SimulatorAppConfig.ACCESS_SIGNED_IN ->
          when (val account = signedInAccount(call)) {
            null ->
              return@post call.problem(
                HttpStatusCode.Unauthorized,
                "simulator_sign_in_required",
                "sign in to run $appId",
              )
            else -> {
              guestAccount = account.takeIf { it.guest }
              Triple(
                SimulatorSessions.Kind.PAGE,
                SimulatorControlPolicy.Tier.VIEWER,
                "github:${account.login}",
              )
            }
          }
        else -> return@post unknown()
      }
    // Continuing a session the desktop handed over: its mode, release and state.
    val resumed =
      request.resume?.let { code ->
        // Checked here, spent only as the session starts (below): a refused request keeps it.
        when (val h = simulator.handoffs.peek(code)) {
          is SimulatorHandoffs.Handoff.Resume ->
            h.takeIf { it.appId == appId }
              ?: return@post call.problem(
                HttpStatusCode.BadRequest,
                "simulator_handoff_invalid",
                "that handoff is for another app",
              )
          else ->
            return@post call.problem(
              HttpStatusCode.NotFound,
              "simulator_handoff_unknown",
              "that handoff has expired or was used; continue from the desktop again",
            )
        }
      }
    val asked =
      startDevices(request).getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_devices_invalid",
          "${it.message}",
        )
      }
    val mode =
      resumed?.let { SimulatorMode.of(it.mode) }
        ?: asked.mode
        ?: (request.mode?.let {
          SimulatorMode.of(it)
            ?: return@post call.problem(
              HttpStatusCode.BadRequest,
              "simulator_mode_unknown",
              "mode is one of ${SimulatorMode.entries.map { m -> m.id }}",
            )
        })
        ?: app.modes.firstNotNullOfOrNull { SimulatorMode.of(it) }
        ?: return@post call.problem(
          HttpStatusCode.UnprocessableEntity,
          "simulator_mode_unavailable",
          "$appId has no APK",
        )
    // Charged only for a start that could run: a malformed request costs a guest nothing.
    val guest = guestAccount != null
    if (guest && simulator.guests?.admitStart(guestAccount!!.login) != true) {
      call.response.headers.append(HttpHeaders.RetryAfter, "600")
      return@post call.problem(
        HttpStatusCode.TooManyRequests,
        "simulator_rate_limited",
        "guests start at most ${simulator.guests?.policy?.startsPerHour ?: 0} sessions an hour; " +
          "try again later",
      )
    }
    // Spent now; given back if the session does not start, so a retry can still resume.
    if (resumed != null && simulator.handoffs.take(request.resume!!) !== resumed) {
      return@post call.problem(
        HttpStatusCode.NotFound,
        "simulator_handoff_unknown",
        "that handoff has expired or was used; continue from the desktop again",
      )
    }
    when (
      val started =
        withContext(Dispatchers.IO) {
            sessions.start(
              appId,
              mode,
              kind,
              tier,
              owner,
              resumed?.version ?: request.version,
              guest = guest,
              // A resume starts the handoff's devices, all at once: the viewer's own choices (a
              // deferred watch beside the phone) need not fit its mode, and the code is spent.
              setups =
                if (resumed == null) asked.setups
                else asked.setups.filterKeys { it in mode.devices },
              deferred = if (resumed == null) asked.deferred else emptySet(),
              resume = resumed?.devices.orEmpty(),
              adb = request.adb,
            )
          }
          .also { simulator.settleGuestStart(guestAccount, it) }
          .also {
            if (it !is SimulatorSessions.Started.Ok && resumed != null) {
              simulator.handoffs.giveBack(request.resume!!, resumed)
            }
          }
    ) {
      is SimulatorSessions.Started.Ok -> {
        call.json(
          HttpStatusCode.Created,
          SIM_JSON.encodeToString(SimulatorStartedV1.serializer(), startedOf(started.session)),
        )
      }
      is SimulatorSessions.Started.Invalid ->
        call.problem(HttpStatusCode.fromValue(started.status), started.code, started.reason)
      is SimulatorSessions.Started.Busy -> {
        call.response.headers.append(HttpHeaders.RetryAfter, "60")
        call.problem(HttpStatusCode.TooManyRequests, "simulator_busy", started.reason)
      }
      is SimulatorSessions.Started.Unavailable ->
        call.problem(HttpStatusCode.ServiceUnavailable, started.code, started.reason)
    }
  }

  // --- A session, by its secret ----------------------------------------------------------------

  fun ApplicationCall.session(): SimulatorSessions.Session? =
    sessions.authorized(
      parameters["sessionId"].orEmpty(),
      request.headers[SIMULATOR_SECRET_HEADER] ?: request.queryParameters["secret"],
    )

  /** The session, for the person who started it or an agent they share it with, and which. */
  fun ApplicationCall.participant(): Pair<SimulatorSessions.Session, SimulatorActor>? {
    session()?.let {
      return it to SimulatorActor(agent = false)
    }
    val token = request.headers[SIMULATOR_SECRET_HEADER] ?: request.queryParameters["secret"]
    val shared = sessions.shared(parameters["sessionId"].orEmpty(), token) ?: return null
    val actor =
      SimulatorActor(
        agent = true,
        token = token,
        name = request.headers[SIMULATOR_AGENT_NAME_HEADER],
      )
    return shared to actor
  }

  /** [participant] for a REST route, whose agent is shown as here from now. */
  fun ApplicationCall.caller(): Pair<SimulatorSessions.Session, SimulatorActor>? =
    participant()?.also { (session, actor) -> session.sharing.called(actor) }

  /** No session of the caller's own: an agent is told what it may not do, anyone else nothing. */
  suspend fun ApplicationCall.notTheirs() =
    if (participant() != null) {
      problem(
        HttpStatusCode.Forbidden,
        "simulator_agent_refused",
        "only the person who started this session can do that",
      )
    } else problem(HttpStatusCode.NotFound, "simulator_session_unknown", "no such session")

  // --- Sharing it with an agent ----------------------------------------------------------------

  // The link an agent drives this same session with (SimulatorSharing); the same one until stopped.
  post("$SIMULATOR_API/sessions/{sessionId}/agent") {
    val session = call.session() ?: return@post call.notTheirs()
    if (session.kind == SimulatorSessions.Kind.EMBED) {
      return@post call.problem(
        HttpStatusCode.Forbidden,
        "simulator_share_refused",
        "an embedded session stays on its page",
      )
    }
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(
        SimulatorAgentLinkV1.serializer(),
        SimulatorAgentLinkV1(
          path = "/agent#${session.id}.${session.sharing.invite()}",
          logs = session.readsLogs,
        ),
      ),
    )
  }
  delete("$SIMULATOR_API/sessions/{sessionId}/agent") {
    val session = call.session() ?: return@delete call.notTheirs()
    session.sharing.stop()
    call.respondText("", status = HttpStatusCode.NoContent)
  }
  // What the link is, for an agent that opens it.
  get("/agent") { call.respondText(SIMULATOR_AGENT_GUIDE, ContentType.Text.Plain) }

  // --- Moving between the web viewer and the desktop window ------------------------------------

  // A one-time code for the other side: the session itself (`stream`) or its state (`resume`).
  post("$SIMULATOR_API/sessions/{sessionId}/handoff") {
    val session = call.session() ?: return@post call.notTheirs()
    if (session.kind == SimulatorSessions.Kind.EMBED) {
      return@post call.problem(
        HttpStatusCode.Forbidden,
        "simulator_handoff_refused",
        "an embedded session stays on its page",
      )
    }
    val body =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCapped(it, 1024) } }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "simulator_request_too_large",
          "request too large",
        )
    val request = runCatching {
      SIM_JSON.decodeFromString(
        SimulatorHandoffRequestV1.serializer(),
        body.decodeToString().ifBlank { "{}" },
      )
    }
      .getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_request_invalid",
          "${it.message}",
        )
      }
    val now = System.currentTimeMillis()
    val handoff =
      when (request.kind) {
        "stream" -> SimulatorHandoffs.Handoff.Stream(session.appId, now, session.id, session.secret)
        "resume" -> {
          // A PR build's APKs are not downloadable as an app's are: it streams only. Nor is an
          // app whose operator keeps its APKs on the server, for anyone but the operator.
          val downloadable =
            !session.appId.startsWith("build:") &&
              (isOperator(call) ||
                withContext(Dispatchers.IO) { registry.get(session.appId) }?.config?.download ==
                  true)
          if (!downloadable) {
            return@post call.problem(
              HttpStatusCode.Conflict,
              "simulator_handoff_refused",
              "this app runs on this server only; stream it to the desktop instead",
            )
          }
          val devices = runCatching {
            withContext(Dispatchers.IO) { sessions.handOver(session) }
          }
            .getOrElse {
              return@post call.problem(
                HttpStatusCode.Conflict,
                "simulator_handoff_failed",
                "could not save the app's state: ${it.message}",
              )
            }
          SimulatorHandoffs.Handoff.Resume(
              session.appId,
              now,
              session.mode.id,
              session.version,
              devices,
            )
            .also {
              if (it.bytes > MAX_HANDOFF_BYTES) {
                return@post call.problem(
                  HttpStatusCode.PayloadTooLarge,
                  "simulator_handoff_too_large",
                  "the app's data is ${it.bytes / 1024 / 1024} MB; at most " +
                    "${MAX_HANDOFF_BYTES / 1024 / 1024} MB moves",
                )
              }
            }
        }
        else ->
          return@post call.problem(
            HttpStatusCode.BadRequest,
            "simulator_request_invalid",
            "kind is stream or resume",
          )
      }
    val actor =
      when {
        isOperator(call) -> "operator"
        else -> signedInAccount(call)?.let { "github:${it.login}" } ?: "session:${session.id}"
      }
    val code =
      simulator.handoffs.put(handoff, actor = actor)
        ?: return@post call.problem(
          HttpStatusCode.ServiceUnavailable,
          "simulator_handoff_busy",
          "too many handoffs in flight; try again in a moment",
        )
    call.json(
      HttpStatusCode.Created,
      SIM_JSON.encodeToString(
        SimulatorHandoffV1.serializer(),
        SimulatorHandoffV1(
          code = code,
          kind = request.kind,
          appId = session.appId,
          expiresAtEpochMillis = simulator.handoffs.expiresAt(handoff),
        ),
      ),
    )
  }

  // Redeem a code, once: the code is the credential.
  post("$SIMULATOR_API/handoffs/{code}") {
    val gone: suspend () -> Unit = {
      call.problem(
        HttpStatusCode.NotFound,
        "simulator_handoff_unknown",
        "that handoff has expired or was used; start it again",
      )
    }
    val redeemed =
      when (val h = simulator.handoffs.take(call.parameters["code"].orEmpty())) {
        null -> return@post gone()
        is SimulatorHandoffs.Handoff.Stream -> {
          val session = sessions.authorized(h.sessionId, h.secret) ?: return@post gone()
          SimulatorHandoffRedeemedV1(
            kind = "stream",
            appId = h.appId,
            mode = session.mode.id,
            version = session.version,
            session = startedOf(session),
          )
        }
        is SimulatorHandoffs.Handoff.Resume ->
          SimulatorHandoffRedeemedV1(
            kind = "resume",
            appId = h.appId,
            mode = h.mode,
            version = h.version,
            devices = h.devices.map { (device, state) -> state.wire(device) },
          )
      }
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(SimulatorHandoffRedeemedV1.serializer(), redeemed),
    )
  }

  // The desktop's state, for the browser to start a session from (`resume` on start).
  post("$SIMULATOR_API/apps/{appId}/handoffs") {
    if (!enabled) {
      return@post call.problem(
        HttpStatusCode.ServiceUnavailable,
        SIMULATOR_DISABLED,
        "this server does not run the simulator",
      )
    }
    val operator = isOperator(call)
    val account = signedInAccount(call)
    if (!operator && account == null) {
      return@post call.problem(
        HttpStatusCode.Unauthorized,
        "simulator_sign_in_required",
        "sign in (android-simulator remote login) to continue in the browser",
      )
    }
    val appId = call.parameters["appId"].orEmpty()
    val app = withContext(Dispatchers.IO) { registry.get(appId) }
    if (app == null || (!operator && app.config.access != SimulatorAppConfig.ACCESS_SIGNED_IN)) {
      return@post call.problem(HttpStatusCode.NotFound, "simulator_app_unknown", "no app $appId")
    }
    val body =
      withContext(Dispatchers.IO) {
        call.receiveStream().use { readCapped(it, MAX_HANDOFF_BYTES * 4 / 3 + 65_536) }
      }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "simulator_handoff_too_large",
          "at most ${MAX_HANDOFF_BYTES / 1024 / 1024} MB of app data moves",
        )
    val upload = runCatching {
      SIM_JSON.decodeFromString(SimulatorHandoffRedeemedV1.serializer(), body.decodeToString())
    }
      .getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_request_invalid",
          "${it.message}",
        )
      }
    val mode =
      upload.mode?.let(SimulatorMode::of)
        ?: return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_mode_unknown",
          "mode is one of ${SimulatorMode.entries.map { m -> m.id }}",
        )
    val devices = runCatching {
      upload.devices.associate { d ->
        val device = requireNotNull(SimulatorDevice.of(d.device)) { "unknown device ${d.device}" }
        require(device in mode.devices) { "${d.device} is not in ${mode.id}" }
        device to
          HandedOver(
            activity = d.activity,
            savedState = d.savedState,
            night = d.night,
            fontScale = d.fontScale,
            data = d.data?.let { java.util.Base64.getDecoder().decode(it) },
          )
      }
    }
      .getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_request_invalid",
          "${it.message}",
        )
      }
    val handoff =
      SimulatorHandoffs.Handoff.Resume(
        appId,
        System.currentTimeMillis(),
        mode.id,
        upload.version,
        devices,
      )
    if (handoff.bytes > MAX_HANDOFF_BYTES) {
      return@post call.problem(
        HttpStatusCode.PayloadTooLarge,
        "simulator_handoff_too_large",
        "at most ${MAX_HANDOFF_BYTES / 1024 / 1024} MB of app data moves",
      )
    }
    val actor = if (operator) "operator" else "github:${account!!.login}"
    val code =
      simulator.handoffs.put(handoff, actor = actor)
        ?: return@post call.problem(
          HttpStatusCode.ServiceUnavailable,
          "simulator_handoff_busy",
          "too many handoffs in flight; try again in a moment",
        )
    call.json(
      HttpStatusCode.Created,
      SIM_JSON.encodeToString(
        SimulatorHandoffV1.serializer(),
        SimulatorHandoffV1(
          code = code,
          kind = "resume",
          appId = appId,
          expiresAtEpochMillis = simulator.handoffs.expiresAt(handoff),
        ),
      ),
    )
  }

  get("$SIMULATOR_API/sessions/{sessionId}") {
    val (session) =
      call.caller()
        ?: return@get call.problem(
          HttpStatusCode.NotFound,
          "simulator_session_unknown",
          "no such session",
        )
    sessions.touch(session)
    call.json(
      HttpStatusCode.OK,
      SIM_JSON.encodeToString(
        SimulatorSessionStatusV1.serializer(),
        session.status(sessions.now(), sessions.queuePosition(session)),
      ),
    )
  }
  // Start a device the session deferred: it joins the running session, paired with the others.
  post("$SIMULATOR_API/sessions/{sessionId}/devices/{device}/start") {
    val (session) =
      call.caller()
        ?: return@post call.problem(
          HttpStatusCode.NotFound,
          "simulator_session_unknown",
          "no such session",
        )
    val device =
      call.device()
        ?: return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_device_unknown",
          "device is one of ${SimulatorDevice.entries.map { it.id }}",
        )
    // Optionally its display and API level, chosen as it starts: `{"profile":…,"sdk":…}`.
    val body =
      withContext(Dispatchers.IO) { call.receiveStream().use { readCapped(it, 1024) } }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "simulator_request_too_large",
          "request too large",
        )
    val setup =
      body
        .decodeToString()
        .takeIf { it.isNotBlank() }
        ?.let { text ->
          runCatching { SIM_JSON.decodeFromString(SimulatorDeviceSetupV1.serializer(), text) }
            .getOrElse {
              return@post call.problem(
                HttpStatusCode.BadRequest,
                "simulator_request_invalid",
                "${it.message}",
              )
            }
            .let { SimulatorDeviceSetup(it.profile, it.sdk) }
        }
    val problem = withContext(Dispatchers.IO) { sessions.startDevice(session, device, setup) }
    if (problem != null) {
      return@post call.problem(
        HttpStatusCode.Conflict,
        "simulator_device_not_started",
        problem,
      )
    }
    call.json(
      HttpStatusCode.Accepted,
      SIM_JSON.encodeToString(
        SimulatorSessionStatusV1.serializer(),
        session.status(sessions.now(), sessions.queuePosition(session)),
      ),
    )
  }
  delete("$SIMULATOR_API/sessions/{sessionId}") {
    val session = call.session() ?: return@delete call.notTheirs()
    withContext(Dispatchers.IO) { sessions.close(session.id, "ended by its viewer") }
    call.respondText("", status = HttpStatusCode.NoContent)
  }
  post("$SIMULATOR_API/sessions/{sessionId}/commands") {
    val (session, actor) =
      call.caller()
        ?: return@post call.problem(
          HttpStatusCode.NotFound,
          "simulator_session_unknown",
          "no such session",
        )
    val body =
      withContext(Dispatchers.IO) {
        call.receiveStream().use { readCapped(it, MAX_COMMAND_BYTES.toLong()) }
      }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "simulator_command_too_large",
          "command too large",
        )
    val message = runCatching {
      SIM_JSON.parseToJsonElement(body.decodeToString()).jsonObject
    }
      .getOrElse {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_command_invalid",
          "a command is a JSON object",
        )
      }
    val reply = withContext(Dispatchers.IO) { runCommand(simulator, session, message, actor) }
    call.json(
      if ((reply["ok"] as? JsonPrimitive)?.booleanOrNull == true) HttpStatusCode.OK
      else HttpStatusCode.UnprocessableEntity,
      reply.toString(),
    )
  }
  // A scenario against the session (SimulatorScenarios): one at a time each, at its tier.
  val scenarioRuns = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
  post("$SIMULATOR_API/sessions/{sessionId}/scenario") {
    val (session, actor) =
      call.caller()
        ?: return@post call.problem(
          HttpStatusCode.NotFound,
          "simulator_session_unknown",
          "no such session",
        )
    val body =
      withContext(Dispatchers.IO) {
        call.receiveStream().use { readCapped(it, SimulatorScenarios.MAX_BYTES.toLong()) }
      }
        ?: return@post call.problem(
          HttpStatusCode.PayloadTooLarge,
          "simulator_scenario_too_large",
          "a scenario is at most ${SimulatorScenarios.MAX_BYTES / 1024} KB",
        )
    val spec =
      try {
        SimulatorScenarios.parse(body.decodeToString())
      } catch (e: SimulatorScenarios.Invalid) {
        return@post call.problem(
          HttpStatusCode.BadRequest,
          "simulator_scenario_invalid",
          e.message ?: "not a scenario",
        )
      }
    if (!scenarioRuns.add(session.id)) {
      return@post call.problem(
        HttpStatusCode.Conflict,
        "simulator_scenario_running",
        "a scenario is already running in this session",
      )
    }
    val result =
      try {
        withContext(Dispatchers.IO) { SimulatorScenarios.run(simulator, session, spec, actor) }
      } finally {
        scenarioRuns.remove(session.id)
      }
    call.json(HttpStatusCode.OK, result.toString())
  }
  get("$SIMULATOR_API/sessions/{sessionId}/screenshot") {
    val (session, actor) =
      call.caller()
        ?: return@get call.problem(
          HttpStatusCode.NotFound,
          "simulator_session_unknown",
          "no such session",
        )
    val device =
      call.request.queryParameters["device"]?.let(SimulatorDevice::of) ?: session.devices.first()
    if (device in session.devices) withContext(Dispatchers.IO) { sessions.wake(session) }
    if (device !in session.devices || session.stage != SimulatorStage.LIVE) {
      return@get call.problem(
        HttpStatusCode.Conflict,
        "simulator_not_live",
        "the session is ${session.stage.id}",
      )
    }
    sessions.touch(session)
    val frame =
      withContext(Dispatchers.IO) { runCatching { sessions.frame(session, device) }.getOrNull() }
        ?: return@get call.problem(
          HttpStatusCode.BadGateway,
          "simulator_no_frame",
          "the simulator returned no screenshot",
        )
    if (session.sharing.revoked(actor)) {
      return@get call.problem(
        HttpStatusCode.NotFound,
        "simulator_session_unknown",
        "no such session",
      )
    }
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.respondBytes(frame.bytes, ContentType.Image.PNG)
  }

  // Experimental: the device's screen as a Remote Compose document (SimulatorRemoteDisplay), for
  // the viewer's `?render=rc`, and the images such documents name.
  get("$SIMULATOR_API/sessions/{sessionId}/displayList.rc") {
    val session =
      call.session()
        ?: return@get call.problem(
          HttpStatusCode.NotFound,
          "simulator_session_unknown",
          "no such session",
        )
    val device =
      call.request.queryParameters["device"]?.let(SimulatorDevice::of) ?: session.devices.first()
    if (device !in session.devices || session.stage != SimulatorStage.LIVE) {
      return@get call.problem(
        HttpStatusCode.Conflict,
        "simulator_not_live",
        "the session is ${session.stage.id}",
      )
    }
    sessions.touch(session)
    // whole: a capture to keep, its images in it, drawn without the service; the live display's
    // images (and its stream) are left as they were.
    val whole = call.request.queryParameters["whole"] == "true"
    val display =
      session.remoteDisplays.computeIfAbsent(device) {
        SimulatorRemoteDisplay(SimulatorRemoteDisplay.imagePrefix(session, device))
      }
    val document =
      withContext(Dispatchers.IO) {
        runCatching {
          if (whole) {
            // A screen beside the device's own (the glasses) names its display; else the one shown.
            val display = call.request.queryParameters["display"]?.toIntOrNull()
            val command =
              JsonObject(
                buildMap {
                  put("cmd", JsonPrimitive("displayList"))
                  put("whole", JsonPrimitive(true))
                  if (display != null) put("display", JsonPrimitive(display))
                },
              )
            val frame =
              sessions.command(
                session,
                SimulatorControlPolicy.Decision.Allowed("displayList", device, command),
              ) as? JsonObject
            return@runCatching frame?.let(DisplayListImages::embedded)
          }
          display.document(liveDisplayList(sessions, session, device))
        }
          .getOrNull()
      }
        ?: return@get call.problem(
          HttpStatusCode.BadGateway,
          "simulator_no_frame",
          "the simulator returned no display list",
        )
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    if (whole) {
      call.response.headers.append(
        HttpHeaders.ContentDisposition,
        "attachment; filename=\"${device.id}${call.request.queryParameters["display"]?.toIntOrNull()?.let { "-$it" }.orEmpty()}.rc\"",
      )
    }
    call.respondBytes(document, ContentType.Application.OctetStream)
  }
  get("$SIMULATOR_API/sessions/{sessionId}/displayList/{device}/{token}/{image}") {
    val session = sessions.get(call.parameters["sessionId"].orEmpty())
    val device = SimulatorDevice.of(call.parameters["device"])
    val sha = call.parameters["image"].orEmpty().removeSuffix(".png")
    val png =
      session
        ?.takeIf {
          java.security.MessageDigest.isEqual(
            it.remoteImageToken.toByteArray(),
            call.parameters["token"].orEmpty().toByteArray(),
          )
        }
        ?.remoteDisplays
        ?.get(device ?: return@get call.respondText("not found", status = HttpStatusCode.NotFound))
        ?.images
        ?.png(sha) ?: return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    // Its address is its content: the same address is always the same image.
    call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=31536000, immutable")
    call.respondBytes(png, ContentType.Image.PNG)
  }

  // A recording the session's viewer made (SimulatorSessionRecording): its screens as an RC stream
  // recording, the input, and the scenario recorded beside it, for `--scenario` to replay.
  get("$SIMULATOR_API/sessions/{sessionId}/recordings/{recording}") {
    val session =
      call.session()
        ?: return@get call.problem(
          HttpStatusCode.NotFound,
          "simulator_session_unknown",
          "no such session",
        )
    val id = call.parameters["recording"].orEmpty().removeSuffix(".rcrec")
    val file =
      session.recordings[id]?.takeIf { it.isFile }
        ?: return@get call.problem(
          HttpStatusCode.NotFound,
          "simulator_recording_unknown",
          "no such recording",
        )
    val name = session.appId.replace(Regex("[^A-Za-z0-9._-]"), "-")
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.response.headers.append(
      HttpHeaders.ContentDisposition,
      "attachment; filename=\"$name.rcrec\"",
    )
    call.respondFile(file)
  }

  // Experimental: the device's screen as an RC stream (SimulatorRemoteDisplay), for the viewer's
  // `?render=rc`: the first document whole, each after it as a changeset from the one the page
  // holds. Binary frames are the stream's messages, both ways. The service watches the device's
  // frames itself, as the session socket does (one screenshot serves both), and on each new one
  // renders the screen and sends what the page lacks; a player that holds the socket alone (the
  // CMP player, `?render=cmp`) needs nothing more. A text "frame" from the page asks for the same
  // at once. A page that has not acked what it holds is sent nothing more until it does, and then
  // the newest screen, skipping those it missed.
  webSocket("$SIMULATOR_API/sessions/{sessionId}/displayList.rcstream") {
    val session = call.session()
    if (session == null) {
      close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "no such session"))
      return@webSocket
    }
    val device =
      call.request.queryParameters["device"]?.let(SimulatorDevice::of) ?: session.devices.first()
    // A viewer page's streams (`viewer=1`) ride on its control socket, which reports whether the
    // page is shown and wakes the session. A stream on its own (a player holding only this socket)
    // is a viewer itself, shown while it is open, and wakes the session as the control socket does:
    // a paused one resumes at once, a hibernated one boots again, and the stream starts once live.
    val standalone = call.request.queryParameters["viewer"] != "1"
    if (device !in session.devices || session.stage.ended) {
      close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "the session is ${session.stage.id}"))
      return@webSocket
    }
    if (standalone) {
      sessions.attach(session)
      val live =
        try {
          withTimeoutOrNull(STANDALONE_WAKE_MILLIS) {
            while (session.stage != SimulatorStage.LIVE && !session.stage.ended) delay(250)
            session.stage == SimulatorStage.LIVE
          } == true
        } catch (e: CancellationException) {
          sessions.detach(session, wasVisible = true)
          throw e
        }
      if (!live) {
        sessions.detach(session, wasVisible = true)
        close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "the session is ${session.stage.id}"))
        return@webSocket
      }
    } else if (session.stage != SimulatorStage.LIVE) {
      close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "the session is ${session.stage.id}"))
      return@webSocket
    }
    val display =
      session.remoteDisplays.computeIfAbsent(device) {
        SimulatorRemoteDisplay(SimulatorRemoteDisplay.imagePrefix(session, device))
      }
    val sender = display.connect()
    val sending = Mutex()
    suspend fun send(messages: List<RcStreamMessage.Downstream>) = sending.withLock {
      for (message in messages) outgoing.send(Frame.Binary(true, message.encode()))
    }
    val frames = Channel<Unit>(Channel.CONFLATED)
    val greeted = CompletableDeferred<Unit>()
    // Each frame the session takes of the device wakes the stream at once: a player in its own
    // frame (the CMP player) cannot nudge it as the viewer page's TypeScript player does.
    val watch = display.watch { frames.trySend(Unit) }
    try {
      send(display.locked { sender.start() })
      frames.trySend(Unit)
      val renderer = launch {
        val displayList = liveDisplayList(sessions, session, device)
        // The page's greeting first: publishing holds the display while it asks the device, and
        // the greeting is what has the stream send the version it has (one written as the session
        // came up), which would otherwise wait out that ask.
        withTimeoutOrNull(STREAM_GREETING_WAIT_MILLIS) { greeted.await() }
        for (signal in frames) {
          val messages =
            withContext(Dispatchers.IO) {
              runCatching { display.publish(sender, displayList) }.getOrNull()
            } ?: continue
          send(messages)
        }
      }
      // A session that ends closes its streams: a page that never closes its own keeps no sender.
      val watcher = launch {
        var seen: Long? = null
        while (sessions.get(session.id) === session && !session.stage.ended) {
          // A hidden viewer is sent nothing: publishing counts as activity, and would keep the
          // session from pausing as hidden. Polling resumes once a viewer shows it again. The
          // format follows the session socket's (JPEG while the screen moves), so both share one
          // cached screenshot rather than this asking for a PNG upgrade of each moving frame.
          val seq =
            if (session.stage == SimulatorStage.LIVE && session.hiddenSinceMillis == null) {
              val format = if (sessions.isActive(session, device)) "jpeg" else "png"
              withContext(Dispatchers.IO) {
                runCatching { sessions.frame(session, device, format = format)?.seq }.getOrNull()
              }
            } else {
              null
            }
          if (seq != null && seq != seen) {
            seen = seq
            frames.trySend(Unit)
          }
          delay(sessions.frameIntervalFor(session).coerceAtLeast(MIN_STREAM_POLL_MILLIS))
        }
        close(CloseReason(CloseReason.Codes.NORMAL, "the session ended"))
      }
      for (frame in incoming) {
        when (frame) {
          is Frame.Binary -> {
            val message =
              runCatching { RcStreamMessage.decodeUpstream(frame.data) }.getOrNull() ?: continue
            send(display.locked { sender.onUpstream(message) })
            greeted.complete(Unit)
          }
          is Frame.Text ->
            if (frame.readText() == "frame") {
              sessions.touch(session)
              frames.trySend(Unit)
            }
          else -> Unit
        }
      }
      watcher.cancel()
      renderer.cancel()
    } finally {
      watch.close()
      frames.close()
      display.locked { sender.close() }
      if (standalone) sessions.detach(session, wasVisible = true)
    }
  }

  webSocket("$SIMULATOR_API/sessions/{sessionId}/ws") {
    val (session, actor) =
      call.participant()
        ?: return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "no such session"))
    serveSimulatorSocket(simulator, session, actor)
  }

  // An adb device's transport: what a host's adb server and the device say, in binary messages
  // whose bounds mean nothing. For who started the session, not an agent they share it with.
  webSocket("$SIMULATOR_API/sessions/{sessionId}/adb") {
    val session =
      call.session()
        ?: return@webSocket close(CloseReason(CloseReason.Codes.VIOLATED_POLICY, "no such session"))
    serveSimulatorAdb(sessions, session)
  }

  // --- Pages -----------------------------------------------------------------------------------

  with(SimulatorWebAssets) { simulatorWebAssets() }

  // rc-players' TypeScript Remote Compose player, which plays the page's control panels. From this
  // origin: the page's script policy allows nothing else.
  val rcPlayer =
    ServeSimulator::class.java.getResourceAsStream("/rc-player/bundle.js")?.use { it.readBytes() }
  get("/rc-player/bundle.js") {
    if (rcPlayer == null) {
      call.respondText("not found", status = HttpStatusCode.NotFound)
      return@get
    }
    respondAsset(call, "bundle.js", rcPlayer, ContentType.Application.JavaScript)
  }

  // rc-players' RC stream receiver (`?render=rc`), a Wasm module and its loaders: it applies the
  // screen's changesets to the document the page's player holds.
  val rcStreamFiles =
    listOf("rcEdits.mjs", "rcEdits.import-object.mjs", "rcEdits.js-builtins.mjs", "rcEdits.wasm")
      .mapNotNull { name ->
        ServeSimulator::class.java.getResourceAsStream("/rc-player/edit-stream/$name")?.use {
          name to it.readBytes()
        }
      }
      .toMap()
  get("/rc-player/edit-stream/{file}") {
    val name = call.parameters["file"].orEmpty()
    val bytes =
      rcStreamFiles[name]
        ?: return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    val type =
      if (name.endsWith(".wasm")) ContentType("application", "wasm")
      else ContentType.Application.JavaScript
    respondAsset(call, "edit-stream/$name", bytes, type)
  }

  // rc-players' Compose Multiplatform player built for the browser (`?render=cmp`), when the build
  // staged one: the viewer frames its page with `?stream=` naming the screen's RC stream, which it
  // opens itself. Only the files the staging listed; read from the jar on each request rather than
  // held, as the whole player is about 30 MB, most of it fonts.
  val rcCmpFiles =
    ServeSimulator::class
      .java
      .getResourceAsStream("/rc-player/cmp/files.txt")
      ?.use { it.readBytes().decodeToString() }
      ?.lines()
      ?.filter { it.isNotBlank() }
      ?.toSet()
      .orEmpty()
  get("/rc-player/cmp/{path...}") {
    val name = call.parameters.getAll("path").orEmpty().joinToString("/")
    if (name !in rcCmpFiles) {
      return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    }
    // A revalidation of a file already hashed needs no read from the jar.
    val known = assetTags["cmp/$name"]
    if (known != null && ifNoneMatchHits(call.request.headers[HttpHeaders.IfNoneMatch], known)) {
      call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=3600")
      call.response.headers.append(HttpHeaders.ETag, known)
      return@get call.respond(HttpStatusCode.NotModified)
    }
    val bytes =
      withContext(Dispatchers.IO) {
        ServeSimulator::class.java.getResourceAsStream("/rc-player/cmp/$name")?.use {
          it.readBytes()
        }
      } ?: return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    if (name == "index.html") {
      call.response.headers.append(HttpHeaders.CacheControl, "no-cache")
      // A player and nothing else: what it plays comes from the stream its URL names, whose
      // secret the framing page holds. Framed by the viewer, and by the embed page in turn, so any
      // ancestor may frame it (this policy's frame-ancestors overrides the edge's X-Frame-Options).
      call.response.headers.append("Content-Security-Policy", rcCmpPolicy)
      call.respondBytes(bytes, rcCmpContentType(name))
    } else {
      respondAsset(call, "cmp/$name", bytes, rcCmpContentType(name))
    }
  }

  // The Google Fonts this host's devices were handed, by family, for a player meeting text that
  // names one (`google:<Family>`): the device names such text rather than sending the file. Each
  // family's faces are a `fonts.json` (fresh each time: a face may arrive later) and the files
  // (kept a week by the browser: a face's file under its name does not change).
  val googleFonts = sessions.runtime.googleFonts()
  get("/fonts/google/{family}/{file}") {
    val family = call.parameters["family"].orEmpty()
    val name = call.parameters["file"].orEmpty()
    if (googleFonts == null) {
      return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    }
    if (name == "fonts.json") {
      val manifest =
        withContext(Dispatchers.IO) { googleFonts.manifest(family) }
          ?: return@get call.respondText("not found", status = HttpStatusCode.NotFound)
      call.response.headers.append(HttpHeaders.CacheControl, "no-cache")
      return@get call.respondText(manifest, ContentType.Application.Json)
    }
    val bytes =
      withContext(Dispatchers.IO) { googleFonts.file(family, name) }
        ?: return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=604800")
    call.respondBytes(bytes, ContentType("font", "ttf"))
  }

  // The apps this visitor could start, linked to their pages; signed out, a way to sign in.
  get("/") {
    val operator = isOperator(call)
    val account = if (operator) null else signedInAccount(call)
    val actor = account?.let { "github:${it.login}" }
    val login = account?.login
    val apps =
      if (enabled) {
        startable(operator, signedIn = actor != null).map {
          summary(it, frameworks = withContext(Dispatchers.IO) { registry.frameworks(it) })
        }
      } else null
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    val shots =
      apps?.associate { a -> a.appId to (simulator.startupShots?.taken(a.appId) ?: emptyMap()) }
        ?: emptyMap()
    val guest = if (account?.guest == true) simulator.guests?.policy else null
    call.respondText(
      page(
        "Android simulator",
        simulatorIndexBody(login, apps, signIn, shots, guest),
      ),
      ContentType.Text.Html,
    )
  }

  // Whether [call]'s caller may see [appId]'s startup screens: whoever could start it, from the
  // index or from an embed anyone may start without a token.
  suspend fun startupShotsVisible(call: ApplicationCall, appId: String): Boolean {
    if (!enabled) return false
    if (registry.get(appId)?.config?.embed?.let { it.enabled && it.anonymous } == true) return true
    val operator = isOperator(call)
    return startable(operator, signedIn = !operator && signedInActor(call) != null).any {
      it.appId == appId
    }
  }

  // An app's startup screen on one device, for the index and for the viewer before it starts: a
  // device's id for its default display, or a display's profile id. Only to whoever could start
  // the app.
  get("/simulator/{appId}/startup/{device}.png") {
    val appId = call.parameters["appId"].orEmpty()
    val named = SimulatorStartupShots.named(call.parameters["device"].orEmpty())
    val visible = named != null && startupShotsVisible(call, appId)
    val png =
      if (visible)
        withContext(Dispatchers.IO) {
          val (device, profile) = named!!
          simulator.startupShots?.png(appId, device, profile)
        }
      else null
    if (png == null) return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    call.response.headers.append(HttpHeaders.CacheControl, "private, max-age=86400")
    call.respondBytes(png, ContentType.Image.PNG)
  }

  get("/simulator/{appId}") {
    val appId = call.parameters["appId"].orEmpty()
    if (!SimulatorAppRegistry.isAppId(appId))
      return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    // A static shell: it learns nothing about the app until its start request is authorized, so
    // the page itself reveals nothing, and is the same for every caller.
    call.respondText(
      page(
        "Simulator",
        simulatorViewerBody(
          appId,
          embed = false,
          allowedParents = emptyList(),
          sdks = withContext(Dispatchers.IO) { sessions.runtime.sdks() },
          signInPath = signIn?.startPath,
        ),
      ),
      ContentType.Text.Html,
    )
  }

  get("/simulator/embed/{appId}") {
    val appId = call.parameters["appId"].orEmpty()
    val app = if (SimulatorAppRegistry.isAppId(appId)) registry.get(appId) else null
    val policy = app?.config?.embed
    if (app == null || policy == null || !policy.enabled || !enabled) {
      return@get call.respondText("not found", status = HttpStatusCode.NotFound)
    }
    call.response.headers.append(HttpHeaders.CacheControl, "no-store")
    call.response.headers.append("Referrer-Policy", "no-referrer")
    // Set here so the server-wide policy (frame-ancestors 'self') is not applied: only the app's
    // listed origins may frame it. The edge proxy's X-Frame-Options skips this path.
    call.response.headers.append("Content-Security-Policy", embedPolicy(policy.origins))
    call.respondText(
      page(
        app.config.label ?: appId,
        simulatorViewerBody(
          appId,
          embed = true,
          allowedParents = policy.origins,
          sdks = withContext(Dispatchers.IO) { sessions.runtime.sdks() },
          label = app.config.label ?: appId,
          modes = app.modes,
          versions = app.versions.map { it.version },
          // This page never reads the app list: the shots it may show come with it, none when
          // this caller could not load them.
          startupShots =
            if (startupShotsVisible(call, appId)) simulator.startupShots?.shots(appId).orEmpty()
            else emptyMap(),
        ),
      ),
      ContentType.Text.Html,
    )
  }
}

/** How long a standalone RC stream waits for the session it woke to be live: a boot's worth. */
private const val STANDALONE_WAKE_MILLIS = 5 * 60_000L

/** The shortest wait between two looks at a device's frame for its RC stream. */
private const val MIN_STREAM_POLL_MILLIS = 16L

/**
 * How long an RC stream waits for its page's greeting before its first publish: a page that never
 * greets is still sent the screen.
 */
private const val STREAM_GREETING_WAIT_MILLIS = 2_000L

/**
 * The CMP player page's CSP: its import map is inline, the player is Wasm, its image loader decodes
 * the screen's images in a worker it starts from a `blob:` URL, and it fetches its emoji font from
 * Google Fonts.
 */
internal val rcCmpPolicy: String =
  listOf(
      "default-src 'self'",
      "script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'",
      "style-src 'self' 'unsafe-inline'",
      "img-src 'self' data: blob:",
      // fonts.gstatic.com: the player's emoji fallback, Noto Color Emoji, which it fetches when
      // a text has emoji; without it an emoji draws as a missing glyph's box.
      "connect-src 'self' https://fonts.gstatic.com",
      "worker-src 'self' blob:",
      "object-src 'none'",
      "base-uri 'none'",
      "form-action 'none'",
      "frame-ancestors *",
    )
    .joinToString("; ")

// Strong validators for the players' files, by name: they come from the service's jar, so they
// change only with a new service, and hashing each once is enough.
private val assetTags = ConcurrentHashMap<String, String>()

internal fun assetTag(bytes: ByteArray): String =
  "\"" +
    java.security.MessageDigest.getInstance("SHA-256").digest(bytes).take(16).joinToString("") {
      "%02x".format(it)
    } +
    "\""

/**
 * True when an `If-None-Match` header names [tag], compared weakly: an edge that compresses the
 * response (zstd, gzip) may hand the browser a weakened `W/` copy of it.
 */
internal fun ifNoneMatchHits(header: String?, tag: String): Boolean =
  header != null &&
    header.split(',').any { it.trim().removePrefix("W/").let { t -> t == tag || t == "*" } }

/**
 * A player file, cached for an hour and then revalidated: the ETag turns a later visit's request
 * for the 20-odd MB of Wasm and fonts into a 304, so the browser keeps its copy (and, for the Wasm,
 * the code it compiled from it) across the hour's expiry.
 */
private suspend fun respondAsset(
  call: ApplicationCall,
  key: String,
  bytes: ByteArray,
  type: ContentType,
) {
  val tag = assetTags.getOrPut(key) { assetTag(bytes) }
  call.response.headers.append(HttpHeaders.CacheControl, "public, max-age=3600")
  call.response.headers.append(HttpHeaders.ETag, tag)
  if (ifNoneMatchHits(call.request.headers[HttpHeaders.IfNoneMatch], tag)) {
    call.respond(HttpStatusCode.NotModified)
    return
  }
  call.respondBytes(bytes, type)
}

internal fun rcCmpContentType(name: String): ContentType =
  when (name.substringAfterLast('.')) {
    "html" -> ContentType.Text.Html
    "js",
    "mjs" -> ContentType.Application.JavaScript
    "wasm" -> ContentType("application", "wasm")
    "json" -> ContentType.Application.Json
    "ttf" -> ContentType("font", "ttf")
    "otf" -> ContentType("font", "otf")
    "woff2" -> ContentType("font", "woff2")
    "txt",
    "md" -> ContentType.Text.Plain
    else -> ContentType.Application.OctetStream
  }

/** The embed page's whole CSP: this origin's script and socket, framed only by [origins]. */
internal fun embedPolicy(origins: List<String>): String =
  listOf(
      "default-src 'self'",
      // wasm-unsafe-eval: `?render=rc`'s stream receiver is a Wasm module, from this origin.
      "script-src 'self' 'unsafe-inline' 'wasm-unsafe-eval'",
      "style-src 'self' 'unsafe-inline'",
      "img-src 'self' data: blob:",
      "connect-src 'self'",
      // 'self': `?render=cmp` frames the CMP player from this origin.
      "frame-src 'self'",
      "object-src 'none'",
      "base-uri 'none'",
      "form-action 'none'",
      "frame-ancestors ${origins.joinToString(" ")}",
    )
    .joinToString("; ")

/**
 * The [builds] that are of [app]: of its repository, and, where that repository has several of
 * [apps], installing one of its packages. A build none of them claims by package is offered on
 * each.
 */
internal fun buildsOf(
  app: SimulatorAppV1,
  apps: List<SimulatorAppV1>,
  builds: List<SimulatorBuildRecord>,
): List<SimulatorBuildRecord> {
  val repository = app.repository() ?: return emptyList()
  val siblings = apps.filter { it.repository().equals(repository, ignoreCase = true) }
  fun packages(a: SimulatorAppV1) = a.apks.map { it.packageName }.toSet()
  return builds.filter { build ->
    build.project.equals(repository, ignoreCase = true) &&
      run {
        val built = build.apks.map { it.packageName }.toSet()
        val claimed = siblings.filter { (packages(it) intersect built).isNotEmpty() }
        claimed.isEmpty() || app in claimed
      }
  }
}

private fun SimulatorAppV1.repository(): String? = config.repository ?: config.release?.repository

private fun summary(
  app: SimulatorAppV1,
  operator: Boolean = false,
  builds: List<SimulatorBuildRecord> = emptyList(),
  startupShots: Map<String, Long> = emptyMap(),
  frameworks: List<String> = emptyList(),
) =
  SimulatorAppSummaryV1(
    appId = app.appId,
    label = app.config.label ?: app.appId,
    description = app.config.description,
    modes = app.modes,
    packages = app.apks.associate { it.device to it.packageName },
    embeddable = app.config.embed.enabled,
    version = app.apks.firstNotNullOfOrNull { it.version },
    versions = app.versions.map { it.version },
    repository = app.repository(),
    downloadable = operator || app.config.download,
    builds =
      builds.map {
        SimulatorAppBuildV1(
          it.buildId,
          pr = it.pr,
          sha = it.shortSha(),
          path = "/b/${it.buildId}",
          branch = it.branch,
          variant = it.variant,
          title = it.prTitle,
          publishedAtEpochMillis = it.createdAtEpochMillis,
        )
      },
    startupShots = startupShots,
    frameworks = frameworks,
  )

/**
 * One command from a client — the socket's or `POST …/commands` — checked against the policy for
 * the session's tier and sent. The reply is `{"ok":true,"result":…}` or `{"ok":false,"error":…}`.
 */
internal fun runCommand(
  simulator: ServeSimulator,
  session: SimulatorSessions.Session,
  message: JsonObject,
  /** Whose command it is, so that others in the session are told; null for the service's own. */
  actor: SimulatorActor? = null,
): JsonObject {
  val id = message["id"]?.takeIf { it is JsonPrimitive && (it.longOrNull != null) }
  fun reply(ok: Boolean, body: Pair<String, JsonElement>) =
    JsonObject(
      buildMap {
        put("type", JsonPrimitive("result"))
        id?.let { put("id", it) }
        put("ok", JsonPrimitive(ok))
        put(body.first, body.second)
      },
    )
  session.sharing.refusal(actor, message)?.let {
    return reply(false, "error" to JsonPrimitive(it))
  }
  return when (
    val decision =
      SimulatorControlPolicy.check(
        message,
        session.devices,
        session.tier,
        session.readsLogs,
        session.setsWatchNetwork,
      )
  ) {
    is SimulatorControlPolicy.Decision.Refused ->
      reply(false, "error" to JsonPrimitive(decision.reason))
    is SimulatorControlPolicy.Decision.Allowed ->
      try {
        val result =
          SimulatorControlPolicy.result(
            decision,
            session.tier,
            simulator.sessions.command(session, decision),
          )
        val completed =
          if (SimulatorControlDocuments.isDocumentRequest(decision)) {
            SimulatorControlDocuments.complete(decision, result) {
              simulator.sessions.command(session, it)
            }
          } else result
        if (session.sharing.revoked(actor)) {
          return reply(false, "error" to JsonPrimitive(SimulatorSharing.REVOKED))
        }
        if (actor != null) session.sharing.input(actor, decision.device, message, result)
        reply(true, "result" to (completed ?: JsonNull))
      } catch (e: SimulatorCommandException) {
        val text =
          SimulatorControlPolicy.redact(
            JsonPrimitive(e.message ?: "failed"),
            simulator.sessions.runtime.hostRoots(),
          )
        reply(false, "error" to text)
      }
  }
}

/**
 * The session's socket. Server → client: `stage` (the [SimulatorSessionStatusV1] fields) whenever
 * the stage changes and once a second while it is on its way, `lane` each time the session becomes
 * live (devices, displays, whether it has a launcher, the commands this tier may send), `frame` per
 * device (`composeai-stream/1`'s frame plus `device`, only when the picture changed), `event`
 * (filtered by [SimulatorControlPolicy.event]), `result` for a command with an `id` or one refused,
 * and `ended`. Client → server: `{"type":"command", "cmd":…, "device"?:…, "id"?:…, …}`,
 * `{"type":"visibility","visible":false}`, `{"type":"requestFrame"}`, `{"type":"wake"}`,
 * `{"type":"view","device":"phone","display":1}` (shows another of the device's displays, as the
 * lane lists them, and sends its input there). A `hello` with `"displays": true` is also sent the
 * frames of each device's other displays (a phone's AI glasses), each frame naming its `display`; a
 * command with a `display` goes to that one.
 *
 * Its loop is what keeps an open-but-unused page cheap: frames are pulled only while the session is
 * live and this page visible, at [SimulatorSessions.frameIntervalFor]'s rate (fast after input, a
 * frame a second when left alone); a hidden page reports it, and the pool pauses the session; any
 * input, or the page showing again, wakes it.
 */
/** The most of the device's adb one WebSocket message carries. */
private const val ADB_MESSAGE_BYTES = 64 * 1024

/** A close frame's reason is at most 123 bytes. */
private const val CLOSE_REASON_CHARS = 100

/**
 * [session]'s adb transport on this socket, until either end goes. Each way waits for its reader,
 * so an install or a video stream holds no more here than a message or two.
 */
private suspend fun DefaultWebSocketServerSession.serveSimulatorAdb(
  sessions: SimulatorSessions,
  session: SimulatorSessions.Session,
) {
  val adb =
    try {
      withContext(Dispatchers.IO) { sessions.connectAdb(session) }
    } catch (e: SimulatorCommandException) {
      return close(
        CloseReason(CloseReason.Codes.TRY_AGAIN_LATER, "${e.message}".take(CLOSE_REASON_CHARS)),
      )
    }
  try {
    val device =
      launch(Dispatchers.IO) {
        val buffer = ByteBuffer.allocate(ADB_MESSAGE_BYTES)
        try {
          while (adb.channel.read(buffer.clear()) >= 0) {
            send(Frame.Binary(true, ByteArray(buffer.flip().remaining()).also(buffer::get)))
          }
        } catch (_: IOException) {
          // Closed under it: the client went, or the session ended.
        }
        close(CloseReason(CloseReason.Codes.NORMAL, "the device closed the connection"))
      }
    for (frame in incoming) {
      if (frame !is Frame.Binary) continue
      adb.received()
      val sent = runCatching {
        withContext(Dispatchers.IO) {
          val data = ByteBuffer.wrap(frame.data)
          while (data.hasRemaining()) adb.channel.write(data)
        }
      }
      if (sent.isFailure) break
    }
    device.cancel()
  } finally {
    // Ends the read above, which cancelling alone does not.
    adb.close()
  }
}

private suspend fun DefaultWebSocketServerSession.serveSimulatorSocket(
  simulator: ServeSimulator,
  session: SimulatorSessions.Session,
  actor: SimulatorActor,
) {
  val sessions = simulator.sessions
  val roots = sessions.runtime.hostRoots()
  val scenarioRecorder =
    java.util.concurrent.atomic.AtomicReference<
      ee.schimke.composeai.simulator.scenario.ScenarioRecorder?,
    >(
      null,
    )
  // The session as an `.rcrec` while a scenario is recorded (SimulatorSessionRecording): its
  // screens' versions, rendered on recordWake (each new frame), and the viewer's input.
  val sessionRecording =
    java.util.concurrent.atomic.AtomicReference<SimulatorSessionRecording?>(null)
  val recordWake = Channel<Unit>(Channel.CONFLATED)
  val events = Channel<String>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
  val listener: (SimulatorDevice, JsonObject) -> Unit = { device, event ->
    scenarioRecorder.get()?.onEvent(event)
    SimulatorControlPolicy.event(event, session.tier, roots)?.let {
      events.trySend(
        buildJsonObject {
          put("type", "event")
          put("device", device.id)
          put("event", it)
        }
          .toString(),
      )
    }
  }
  session.listeners += listener
  // Sharing stopped: an agent's socket is told, and closed.
  val stopped = Channel<Unit>(Channel.CONFLATED)
  sessions.attach(session)
  session.sharing.join(actor, deliver = { events.trySend(it) }, stop = { stopped.trySend(Unit) })
  val visible = java.util.concurrent.atomic.AtomicBoolean(true)
  val wantFrame = java.util.concurrent.atomic.AtomicBoolean(true)
  val clientBinary = java.util.concurrent.atomic.AtomicBoolean(false)
  val clientJpeg = java.util.concurrent.atomic.AtomicBoolean(false)
  val clientAck = java.util.concurrent.atomic.AtomicBoolean(false)
  /** Whether this viewer shows a device's other displays (its glasses) beside its own. */
  val clientDisplays = java.util.concurrent.atomic.AtomicBoolean(false)
  /**
   * Whether this viewer draws the device's screen from its frames' pictures. One that draws it
   * otherwise (an RC player, `?render=rc`) says `pictures: false`, and its frames carry only their
   * header (`codec: "none"`): still the signal that the screen changed, without the image. Side
   * displays always carry theirs.
   */
  val clientPictures = java.util.concurrent.atomic.AtomicBoolean(true)
  val clientAudio = java.util.concurrent.atomic.AtomicBoolean(false)
  val audioEnabled = java.util.concurrent.atomic.AtomicBoolean(false)
  val frameWake = Channel<Unit>(Channel.CONFLATED)
  val audioWake = Channel<Unit>(Channel.CONFLATED)
  val commands = SocketCommandQueue()
  val ackLock = Any()
  val unacked = ArrayDeque<Long>()
  var lastFrameSentAt = 0L
  try {
    coroutineScope {
      launch { for (e in events) send(Frame.Text(e)) }
      launch {
        stopped.receive()
        send(
          Frame.Text(
            buildJsonObject {
              put("type", "ended")
              put("stage", "detached")
              put("code", "simulator_share_stopped")
              put("reason", "the person stopped sharing this session")
            }
              .toString(),
          ),
        )
        close(CloseReason(CloseReason.Codes.NORMAL, "sharing stopped"))
        // At once, not when the client answers the close: nothing more of the session is sent.
        this@coroutineScope.cancel()
      }
      // The person's page: whether the session is shared, and which agents are in it.
      if (!actor.agent && session.kind != SimulatorSessions.Kind.EMBED)
        launch {
          var last: String? = null
          while (isActive) {
            val now = session.sharing.message()
            if (now != last && (last != null || session.sharing.shared)) send(Frame.Text(now))
            last = now
            delay(AGENTS_POLL_MILLIS)
          }
        }
      launch {
        while (isActive) {
          val message = commands.take() ?: break
          val reply =
            withContext(Dispatchers.IO) {
              scenarioRecorder.get()?.onCommand(message)
              runCommand(simulator, session, message, actor).also { reply ->
                val recording = sessionRecording.get()
                if (recording != null && (reply["ok"] as? JsonPrimitive)?.booleanOrNull == true) {
                  val named = (message["device"] as? JsonPrimitive)?.contentOrNull
                  val device = named?.let(SimulatorDevice::of) ?: session.devices.first()
                  recording.command(device, message)
                }
              }
            }
          // A command without an id is fire-and-forget (a drag's moves, wheel scrolls); only
          // failures answer.
          if (message["id"] != null || (reply["ok"] as? JsonPrimitive)?.booleanOrNull != true) {
            send(Frame.Text(reply.toString()))
          }
          frameWake.trySend(Unit)
        }
      }
      launch {
        for (signal in recordWake) {
          val recording = sessionRecording.get() ?: continue
          for (device in session.devices) {
            val display =
              session.remoteDisplays.computeIfAbsent(device) {
                SimulatorRemoteDisplay(SimulatorRemoteDisplay.imagePrefix(session, device))
              }
            withContext(Dispatchers.IO) {
              runCatching {
                val document =
                  display.document(liveDisplayList(sessions, session, device)) ?: return@runCatching
                recording.version(device, document, display.imagesByUrl())
              }
            }
          }
        }
      }
      launch {
        val audioSeq = HashMap<SimulatorDevice, Long>()
        val lastPlaying = HashMap<SimulatorDevice, Boolean>()
        val lastLevel = HashMap<SimulatorDevice, Double>()
        var wasEnabled = false
        while (isActive) {
          val stage = session.stage
          if (stage.ended) break
          if (
            clientAudio.get() &&
              stage == SimulatorStage.LIVE &&
              visible.get() &&
              session.supportsAudio
          ) {
            val enabled = audioEnabled.get()
            if (enabled != wasEnabled) {
              // Anchor at the live tail when unmuting so the browser hears live audio rather than
              // replaying stale buffered seconds.
              audioSeq.clear()
              wasEnabled = enabled
            }
            var anyPlaying = false
            for (device in session.devices) {
              val since = if (enabled) audioSeq[device] ?: -1L else -1L
              val chunk =
                withContext(Dispatchers.IO) {
                  runCatching { sessions.audio(session, device, since, wantPcm = enabled) }
                    .getOrNull()
                } ?: continue
              audioSeq[device] = chunk.seq
              if (chunk.playing) anyPlaying = true
              val prevPlaying = lastPlaying[device] ?: false
              val prevLevel = lastLevel[device] ?: 0.0
              if (enabled && chunk.pcm16.isNotEmpty()) {
                if (clientBinary.get()) {
                  send(Frame.Binary(true, binaryAudioPacket(chunk)))
                } else {
                  send(Frame.Text(audioMessage(chunk, includePcm = true)))
                }
                lastPlaying[device] = chunk.playing
                lastLevel[device] = chunk.level
              } else if (
                chunk.playing ||
                  chunk.playing != prevPlaying ||
                  kotlin.math.abs(chunk.level - prevLevel) >= 0.01
              ) {
                send(Frame.Text(audioMessage(chunk, includePcm = false)))
                lastPlaying[device] = chunk.playing
                lastLevel[device] = chunk.level
              }
            }
            val waitMs =
              when {
                enabled && anyPlaying -> AUDIO_STREAM_INTERVAL_MILLIS
                enabled -> AUDIO_IDLE_UNMUTED_INTERVAL_MILLIS
                anyPlaying -> AUDIO_LEVEL_INTERVAL_MILLIS
                else -> AUDIO_IDLE_MUTED_INTERVAL_MILLIS
              }
            withTimeoutOrNull(waitMs) { audioWake.receive() }
          } else {
            wasEnabled = false
            audioSeq.clear()
            withTimeoutOrNull(250) { audioWake.receive() }
          }
        }
      }
      launch {
        var lastStage: SimulatorStage? = null
        var lastLane = session.laneVersion.get()
        var sentAt = 0L
        val sent = HashMap<SimulatorDevice, Long>()
        val sentSide = HashMap<Pair<SimulatorDevice, Int>, Long>()
        val maxInFlight = session.devices.size.coerceAtLeast(1) + 1
        while (isActive) {
          val tickStart = System.currentTimeMillis()
          val stage = session.stage
          // A device asked for later: its progress each second, and the new lane once it is up.
          val lane = session.laneVersion.get()
          if (
            lane != lastLane && stage == SimulatorStage.LIVE && lastStage == SimulatorStage.LIVE
          ) {
            lastLane = lane
            send(Frame.Text(stageMessage(sessions, session)))
            send(Frame.Text(laneMessage(session, sessions.now())))
            wantFrame.set(true)
            sentAt = tickStart
          }
          if (
            stage != lastStage ||
              (!stage.holdsMemory || stage.booting || session.startingDevices.isNotEmpty()) &&
                tickStart - sentAt >= 1_000
          ) {
            send(Frame.Text(stageMessage(sessions, session)))
            // The lane only when the session comes up: a progress tick while a device starts
            // would rebuild the screens of those running.
            if (
              stage != lastStage &&
                stage == SimulatorStage.LIVE &&
                lastStage != SimulatorStage.PAUSED
            ) {
              lastLane = session.laneVersion.get()
              send(Frame.Text(laneMessage(session, sessions.now())))
              wantFrame.set(true)
              audioWake.trySend(Unit)
              // A page that draws the screen from its RC stream (`?render=rc`, `cmp`) opens that
              // stream only once this first frame reaches it, and its player starts after: the
              // first document is written meanwhile, for the stream to send as it opens.
              if (!clientPictures.get()) {
                for (device in session.devices) {
                  launch(Dispatchers.IO) { prewarmRemoteDisplay(sessions, session, device) }
                }
              }
            }
            lastStage = stage
            sentAt = tickStart
          }
          if (stage.ended) break
          if (stage == SimulatorStage.LIVE && visible.get()) {
            if (clientAck.get()) {
              val stalled =
                synchronized(ackLock) {
                  if (unacked.size >= maxInFlight) {
                    if (tickStart - lastFrameSentAt < FRAME_ACK_TIMEOUT_MILLIS) {
                      true
                    } else {
                      unacked.clear()
                      false
                    }
                  } else {
                    false
                  }
                }
              if (stalled) {
                withTimeoutOrNull(50) { frameWake.receive() }
                continue
              }
            }
            // Taken, not read and cleared after the tick: a request (requestFrame, pictures on, a
            // new view) that comes while this tick sends is for the next one, not lost with it.
            val forced = wantFrame.getAndSet(false)
            for (device in session.devices) {
              val format =
                if (clientJpeg.get() && sessions.isActive(session, device)) "jpeg" else "png"
              val frame =
                withContext(Dispatchers.IO) {
                  runCatching { sessions.frame(session, device, format = format) }.getOrNull()
                } ?: continue
              if (forced || sent[device] != frame.seq) {
                if (clientAck.get()) {
                  synchronized(ackLock) {
                    unacked.addLast(frame.seq)
                    lastFrameSentAt = System.currentTimeMillis()
                  }
                }
                val picture = clientPictures.get()
                if (clientBinary.get()) {
                  send(Frame.Binary(true, binaryFramePacket(frame, picture)))
                } else {
                  send(Frame.Text(frameMessage(frame, picture)))
                }
                sent[device] = frame.seq
                if (sessionRecording.get() != null) recordWake.trySend(Unit)
              }
              if (!clientDisplays.get()) continue
              for (side in sessions.sideDisplays(session, device)) {
                val sideFrame =
                  withContext(Dispatchers.IO) {
                    runCatching { sessions.sideFrame(session, device, side.id, format = format) }
                      .getOrNull()
                  } ?: continue
                if (!forced && sentSide[device to side.id] == sideFrame.seq) continue
                if (clientAck.get()) {
                  synchronized(ackLock) {
                    unacked.addLast(sideFrame.seq)
                    lastFrameSentAt = System.currentTimeMillis()
                  }
                }
                if (clientBinary.get()) {
                  send(Frame.Binary(true, binaryFramePacket(sideFrame)))
                } else {
                  send(Frame.Text(frameMessage(sideFrame)))
                }
                sentSide[device to side.id] = sideFrame.seq
              }
            }
            val interval = sessions.frameIntervalFor(session)
            val waitMs = (interval - (System.currentTimeMillis() - tickStart)).coerceAtLeast(0L)
            if (waitMs > 0) withTimeoutOrNull(waitMs) { frameWake.receive() }
          } else {
            withTimeoutOrNull(200) { frameWake.receive() }
          }
        }
        send(Frame.Text(endedMessage(session)))
        close(CloseReason(CloseReason.Codes.NORMAL, session.stage.id))
      }
      for (incoming in incoming) {
        val text = (incoming as? Frame.Text)?.readText() ?: continue
        if (text.length > MAX_COMMAND_BYTES) continue
        val message =
          runCatching { SIM_JSON.parseToJsonElement(text).jsonObject }.getOrNull() ?: continue
        when ((message["type"] as? JsonPrimitive)?.contentOrNull) {
          "hello" -> {
            if (actor.agent) actor.name = (message["name"] as? JsonPrimitive)?.contentOrNull
            if ((message["binary"] as? JsonPrimitive)?.booleanOrNull == true) {
              clientBinary.set(true)
            }
            if ((message["ack"] as? JsonPrimitive)?.booleanOrNull == true) {
              clientAck.set(true)
            }
            if ((message["displays"] as? JsonPrimitive)?.booleanOrNull == true) {
              clientDisplays.set(true)
            }
            (message["pictures"] as? JsonPrimitive)?.booleanOrNull?.let { clientPictures.set(it) }
            if ((message["audio"] as? JsonPrimitive)?.booleanOrNull == true) {
              clientAudio.set(true)
              audioWake.trySend(Unit)
            }
            val codecs = runCatching {
              message["codecs"]?.jsonArray?.mapNotNull { it as? JsonPrimitive }
            }
              .getOrNull()
              ?.mapNotNull { it.contentOrNull }
              .orEmpty()
            if ("jpeg" in codecs) clientJpeg.set(true)
            frameWake.trySend(Unit)
          }
          "audio" -> {
            val enabled = (message["enabled"] as? JsonPrimitive)?.booleanOrNull ?: continue
            clientAudio.set(true)
            audioEnabled.set(enabled)
            audioWake.trySend(Unit)
          }
          "record" -> {
            val action = (message["action"] as? JsonPrimitive)?.contentOrNull ?: continue
            when (action) {
              "start" -> {
                val rec =
                  ee.schimke.composeai.simulator.scenario.ScenarioRecorder(
                    name = session.appId.replace(Regex("[^A-Za-z0-9._-]"), "-"),
                    query = { q ->
                      runCatching {
                        val r = runCommand(simulator, session, q)
                        (r["result"] as? JsonObject) ?: r
                      }
                        .getOrNull()
                    },
                  )
                scenarioRecorder.set(rec)
                val recordingId = SimulatorSessions.token(12)
                val file =
                  java.nio.file.Files.createTempFile("android-simulator-", ".rcrec").toFile()
                session.recordings[recordingId] = file
                sessionRecording
                  .getAndSet(
                    SimulatorSessionRecording(
                      recordingId,
                      file,
                      SimulatorSessionRecording.meta(session.appId, session.devices),
                    ),
                  )
                  ?.abandon()
                recordWake.trySend(Unit)
                send(
                  Frame.Text(
                    buildJsonObject {
                      put("type", "record")
                      put("recording", true)
                      put("steps", 0)
                    }
                      .toString(),
                  ),
                )
              }
              "stop" -> {
                val rec = scenarioRecorder.getAndSet(null)
                val result = rec?.finish()
                val recording = sessionRecording.getAndSet(null)
                recording?.let {
                  withContext(Dispatchers.IO) {
                    it.finish(rec?.name ?: "scenario", result?.scenarioYaml, result?.stateYaml)
                  }
                }
                send(
                  Frame.Text(
                    buildJsonObject {
                      put("type", "record")
                      put("recording", false)
                      put("steps", result?.stepCount ?: 0)
                      result?.scenarioYaml?.let { put("yaml", it) }
                      result?.stateYaml?.let { put("stateYaml", it) }
                      // The session as an `.rcrec`: its screens, the input, and the scenario.
                      recording?.let {
                        put(
                          "rcrec",
                          "$SIMULATOR_API/sessions/${session.id}/recordings/${it.id}.rcrec",
                        )
                      }
                    }
                      .toString(),
                  ),
                )
              }
            }
          }
          "frameAck" -> {
            val ackSeq = (message["seq"] as? JsonPrimitive)?.longOrNull ?: continue
            synchronized(ackLock) {
              unacked.remove(ackSeq)
              while (unacked.isNotEmpty() && unacked.first() <= ackSeq) unacked.removeFirst()
            }
            frameWake.trySend(Unit)
          }
          "command" -> {
            if (!commands.enqueue(message)) {
              val reply = buildJsonObject {
                put("type", "result")
                message["id"]?.let { put("id", it) }
                put("ok", false)
                put("error", "too many commands queued")
              }
              send(Frame.Text(reply.toString()))
            }
          }
          "visibility" -> {
            val now = (message["visible"] as? JsonPrimitive)?.booleanOrNull ?: true
            if (visible.getAndSet(now) != now) {
              withContext(Dispatchers.IO) { sessions.visibility(session, now) }
              if (now) {
                wantFrame.set(true)
                frameWake.trySend(Unit)
                audioWake.trySend(Unit)
              }
            }
          }
          "wake" -> {
            withContext(Dispatchers.IO) { sessions.wake(session) }
            frameWake.trySend(Unit)
            audioWake.trySend(Unit)
          }
          "requestFrame" -> {
            wantFrame.set(true)
            frameWake.trySend(Unit)
          }
          // Pictures on or off for this viewer's main screens (see clientPictures); turned on, the
          // current one comes at once.
          "pictures" -> {
            val enabled = (message["enabled"] as? JsonPrimitive)?.booleanOrNull ?: continue
            if (clientPictures.getAndSet(enabled) != enabled && enabled) {
              wantFrame.set(true)
              frameWake.trySend(Unit)
            }
          }
          "view" -> {
            val device =
              SimulatorDevice.of((message["device"] as? JsonPrimitive)?.contentOrNull)?.takeIf {
                it in session.devices
              } ?: continue
            val display = (message["display"] as? JsonPrimitive)?.intOrNull ?: continue
            if (withContext(Dispatchers.IO) { sessions.view(session, device, display) }) {
              wantFrame.set(true)
              frameWake.trySend(Unit)
            }
          }
        }
      }
      // The client went away: stop the loops with it.
      commands.close()
      coroutineContext[kotlinx.coroutines.Job]?.cancelChildren()
    }
  } catch (_: CancellationException) {
    // Closed; the session lives on for its reconnect grace, paused once nobody sees it.
  } finally {
    session.listeners -= listener
    session.sharing.leave(actor)
    stopped.close()
    events.close()
    commands.close()
    frameWake.close()
    audioWake.close()
    recordWake.close()
    // A recording the viewer left without stopping: the file plays to its last whole record.
    sessionRecording.getAndSet(null)?.abandon()
    sessions.detach(session, wasVisible = visible.get())
  }
}

private const val FRAME_ACK_TIMEOUT_MILLIS = 800L
/** How soon a page hears that an agent came or went. */
private const val AGENTS_POLL_MILLIS = 500L
private const val AUDIO_STREAM_INTERVAL_MILLIS = 60L
private const val AUDIO_IDLE_UNMUTED_INTERVAL_MILLIS = 250L
private const val AUDIO_LEVEL_INTERVAL_MILLIS = 150L
private const val AUDIO_IDLE_MUTED_INTERVAL_MILLIS = 500L

/**
 * Ordered per-socket command queue that never blocks the WebSocket reader and coalesces consecutive
 * fire-and-forget pointer moves, wheel scrolls and watch crown turns while an earlier command is in
 * flight, preventing input backlog without dropping discrete gestures or reordering.
 */
internal class SocketCommandQueue(private val maxSize: Int = 128) {
  private val lock = Any()
  private val queue = ArrayDeque<JsonObject>()
  private val signal = Channel<Unit>(Channel.CONFLATED)

  /**
   * Appends [message] (or coalesces it into the tail). Returns `false` if the queue is at capacity
   * with no drop-safe command to evict so the caller can send an explicit error reply.
   */
  fun enqueue(message: JsonObject): Boolean {
    synchronized(lock) {
      if (queue.isNotEmpty()) {
        val merged = coalesce(queue.last(), message)
        if (merged != null) {
          queue[queue.lastIndex] = merged
          signal.trySend(Unit)
          return true
        }
      }
      if (queue.size >= maxSize) {
        val drop = queue.indexOfFirst { isDropSafe(it) }
        if (drop >= 0) {
          queue.removeAt(drop)
        } else if (!endsTouch(message) || queue.size >= maxSize + TOUCH_UP_HEADROOM) {
          return false
        }
      }
      queue.addLast(message)
    }
    signal.trySend(Unit)
    return true
  }

  suspend fun take(): JsonObject? {
    while (true) {
      synchronized(lock) { if (queue.isNotEmpty()) return queue.removeFirst() }
      signal.receiveCatching().getOrNull() ?: return null
    }
  }

  fun close() {
    signal.close()
  }

  internal fun snapshot(): List<JsonObject> = synchronized(lock) { queue.toList() }

  private companion object {
    const val TOUCH_UP_HEADROOM = 16

    /** A streamed pointer command: a screen `touch` or a glasses `touchpad` with an `action`. */
    fun isPointer(m: JsonObject): Boolean =
      (m["cmd"] as? JsonPrimitive)?.contentOrNull.let { it == "touch" || it == "touchpad" } &&
        m["action"] is JsonPrimitive

    fun isDropSafe(m: JsonObject): Boolean =
      m["id"] == null &&
        (isPointer(m) && (m["action"] as? JsonPrimitive)?.contentOrNull == "move" ||
          isCameraFrame(m))

    /** A live camera frame and nothing else: the next one replaces it. */
    fun isCameraFrame(m: JsonObject): Boolean =
      (m["cmd"] as? JsonPrimitive)?.contentOrNull == "camera" &&
        m.containsKey("frame") &&
        m.keys.all { it in setOf("type", "cmd", "device", "frame") }

    fun endsTouch(m: JsonObject): Boolean =
      isPointer(m) && (m["action"] as? JsonPrimitive)?.contentOrNull in TOUCH_ENDS

    val TOUCH_ENDS = setOf("pointerUp", "up", "cancel")

    /**
     * One move for two: the later position, carrying the earlier's samples in its `history` when
     * both are timed, so the simulator still sees the path and speed the finger took. Several
     * fingers' moves carry no samples: the later one stands for both.
     */
    fun mergeMoves(prev: JsonObject, next: JsonObject): JsonObject {
      if ("pointers" in prev || "pointers" in next) return next
      val t = prev["t"] as? JsonPrimitive ?: return next
      val x = prev["x"] as? JsonPrimitive ?: return next
      val y = prev["y"] as? JsonPrimitive ?: return next
      if (next["t"] == null) return next
      val samples =
        buildList<JsonElement> {
          addAll((prev["history"] as? JsonArray).orEmpty())
          add(JsonArray(listOf(x, y, t)))
          addAll((next["history"] as? JsonArray).orEmpty())
        }
      return JsonObject(
        next + ("history" to JsonArray(samples.takeLast(SimulatorControlPolicy.TOUCH_HISTORY))),
      )
    }

    fun coalesce(prev: JsonObject, next: JsonObject): JsonObject? {
      if (prev["id"] != null || next["id"] != null) return null
      val cmd = (prev["cmd"] as? JsonPrimitive)?.contentOrNull ?: return null
      if (cmd != (next["cmd"] as? JsonPrimitive)?.contentOrNull) return null
      if (
        (prev["device"] as? JsonPrimitive)?.contentOrNull !=
          (next["device"] as? JsonPrimitive)?.contentOrNull
      ) {
        return null
      }
      if (prev["display"] != next["display"]) return null
      return when (cmd) {
        "camera" -> if (isCameraFrame(prev) && isCameraFrame(next)) next else null
        "touch",
        "touchpad" ->
          if (
            (prev["action"] as? JsonPrimitive)?.contentOrNull == "move" &&
              (next["action"] as? JsonPrimitive)?.contentOrNull == "move"
          ) {
            mergeMoves(prev, next)
          } else null
        "scroll" -> {
          val v1 = (prev["vscroll"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
          val v2 = (next["vscroll"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
          val h1 = (prev["hscroll"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
          val h2 = (next["hscroll"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
          val v = (v1 + v2).coerceIn(-50.0, 50.0)
          val h = (h1 + h2).coerceIn(-50.0, 50.0)
          JsonObject(
            prev + next + mapOf("vscroll" to JsonPrimitive(v), "hscroll" to JsonPrimitive(h)),
          )
        }
        "rotary" -> {
          val prevCount = (prev["count"] as? JsonPrimitive)?.longOrNull ?: 1L
          val nextCount = (next["count"] as? JsonPrimitive)?.longOrNull ?: 1L
          val prevSettle = (prev["settleMs"] as? JsonPrimitive)?.longOrNull
          val nextSettle = (next["settleMs"] as? JsonPrimitive)?.longOrNull
          if (prevCount != 1L || nextCount != 1L || prevSettle != 0L || nextSettle != 0L) {
            return null
          }
          val d1 = (prev["delta"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
          val d2 = (next["delta"] as? JsonPrimitive)?.doubleOrNull ?: 0.0
          val d = (d1 + d2).coerceIn(-20.0, 20.0)
          JsonObject(prev + next + ("delta" to JsonPrimitive(d)))
        }
        else -> null
      }
    }
  }
}

/**
 * Binary WebSocket frame packet: 2-byte big-endian UTF-8 JSON header length, followed by the header
 * JSON (`device`, `seq`, `codec`, `widthPx`, `heightPx`), followed by the raw encoded image bytes.
 * Without its [picture], the codec is `none` and nothing follows the header.
 */
internal fun binaryFramePacket(frame: SimulatorSessions.Frame, picture: Boolean = true): ByteArray {
  val header = buildJsonObject {
    put("device", frame.device.id)
    frame.display?.let { put("display", it) }
    put("seq", frame.seq)
    put("codec", if (picture) frame.codec else "none")
    put("widthPx", frame.widthPx)
    put("heightPx", frame.heightPx)
  }
    .toString()
    .toByteArray(Charsets.UTF_8)
  val payload = if (picture) frame.bytes else ByteArray(0)
  val out = ByteArray(2 + header.size + payload.size)
  out[0] = ((header.size ushr 8) and 0xFF).toByte()
  out[1] = (header.size and 0xFF).toByte()
  System.arraycopy(header, 0, out, 2, header.size)
  System.arraycopy(payload, 0, out, 2 + header.size, payload.size)
  return out
}

/**
 * Binary WebSocket audio packet: 2-byte big-endian UTF-8 JSON header length, followed by the header
 * JSON (`type: "audio"`, `device`, `seq`, `sampleRate`, `channels`, `playing`, `level`), followed
 * by raw 16-bit signed little-endian interleaved PCM bytes.
 */
internal fun binaryAudioPacket(chunk: SimulatorSessions.AudioChunk): ByteArray {
  val header = buildJsonObject {
    put("type", "audio")
    put("device", chunk.device.id)
    put("seq", chunk.seq)
    put("sampleRate", chunk.sampleRate)
    put("channels", chunk.channels)
    put("playing", chunk.playing)
    put("level", chunk.level)
  }
    .toString()
    .toByteArray(Charsets.UTF_8)
  val payload = chunk.pcm16
  val out = ByteArray(2 + header.size + payload.size)
  out[0] = ((header.size ushr 8) and 0xFF).toByte()
  out[1] = (header.size and 0xFF).toByte()
  System.arraycopy(header, 0, out, 2, header.size)
  System.arraycopy(payload, 0, out, 2 + header.size, payload.size)
  return out
}

private fun audioMessage(chunk: SimulatorSessions.AudioChunk, includePcm: Boolean): String =
  buildJsonObject {
    put("type", "audio")
    put("device", chunk.device.id)
    put("seq", chunk.seq)
    put("sampleRate", chunk.sampleRate)
    put("channels", chunk.channels)
    put("playing", chunk.playing)
    put("level", chunk.level)
    if (includePcm) {
      val b64 = chunk.pcmBase64 ?: java.util.Base64.getEncoder().encodeToString(chunk.pcm16)
      if (b64.isNotEmpty()) put("pcmBase64", b64)
    }
  }
  .toString()

private fun kotlinx.coroutines.Job.cancelChildren() = children.forEach { it.cancel() }

private fun stageMessage(sessions: SimulatorSessions, session: SimulatorSessions.Session): String {
  val now = sessions.now()
  val status =
    SIM_JSON.encodeToJsonElement(
        SimulatorSessionStatusV1.serializer(),
        session.status(now, sessions.queuePosition(session)),
      )
      .jsonObject
  return JsonObject(mapOf("type" to JsonPrimitive("stage")) + status).toString()
}

private fun laneMessage(session: SimulatorSessions.Session, now: Long): String = buildJsonObject {
  put("type", "lane")
  put("protocol", "composeai-simulator/1")
  put("mode", session.mode.id)
  put("tier", session.tier.id)
  // A watch app with complication sources or Wear Widgets gets the watch's system UI by default.
  put(
    "launcher",
    session.launch.launcher ||
      session.launch.apks[SimulatorDevice.WATCH]?.let {
        runCatching { AppSimulatorLauncher.hasWearSurfaces(it) }.getOrDefault(false)
      } == true,
  )
  put(
    "pending",
    kotlinx.serialization.json.JsonArray(
      session.deviceStates().filterValues { it != "running" }.keys.map { JsonPrimitive(it.id) },
    ),
  )
  put("remainingMillis", (session.deadlineMillis - now).coerceAtLeast(0))
  put(
    "devices",
    kotlinx.serialization.json.JsonArray(
      session.devices.map { d ->
        val display = session.displayOf(d)
        buildJsonObject {
          put("device", d.id)
          // The display it started as, for the page to offer a foldable's fold controls.
          (session.setupOverrides[d] ?: session.launch.setups[d])?.profile?.let {
            put("profile", it)
          }
          display?.let {
            put("widthPx", it.widthPx)
            put("heightPx", it.heightPx)
            put("round", it.round)
          }
          session.displayLists[d]?.let { listed ->
            put("display", session.viewDisplay[d] ?: listed.first().id)
            put(
              "displays",
              kotlinx.serialization.json.JsonArray(
                listed.map { shown ->
                  buildJsonObject {
                    put("id", shown.id)
                    put("name", shown.name)
                    put("widthPx", shown.widthPx)
                    put("heightPx", shown.heightPx)
                  }
                },
              ),
            )
          }
        }
      },
    ),
  )
  put(
    "commands",
    kotlinx.serialization.json.JsonArray(
      SimulatorControlPolicy.commands(session.tier, session.readsLogs, session.setsWatchNetwork)
        .map(::JsonPrimitive),
    ),
  )
  // A viewer sets the watch's network, never the phone's.
  if (session.tier == SimulatorControlPolicy.Tier.VIEWER && session.setsWatchNetwork) {
    put(
      "commandDevices",
      buildJsonObject {
        put(
          "network",
          kotlinx.serialization.json.JsonArray(listOf(JsonPrimitive(SimulatorDevice.WATCH.id))),
        )
      },
    )
  }
}
  .toString()

private fun frameMessage(frame: SimulatorSessions.Frame, picture: Boolean = true): String =
  buildJsonObject {
    put("type", "frame")
    put("device", frame.device.id)
    frame.display?.let { put("display", it) }
    put("seq", frame.seq)
    put("codec", if (picture) frame.codec else "none")
    put("widthPx", frame.widthPx)
    put("heightPx", frame.heightPx)
    if (picture) put("dataBase64", frame.pngBase64)
  }
  .toString()

private fun endedMessage(session: SimulatorSessions.Session): String = buildJsonObject {
  put("type", "ended")
  put("stage", session.stage.id)
  session.failureCode?.let { put("code", it) }
  session.failureReason?.let { put("reason", it) }
}
  .toString()

/** The most app state one handoff carries, zipped: what a runner frame holds as base64. */
internal const val MAX_HANDOFF_BYTES: Long = 10L * 1024 * 1024

/**
 * Copy [input] to [target] through a small buffer, stopping as soon as it passes [max] bytes: false
 * then, with what was copied left in [target] for the caller to delete.
 */
internal fun copyCapped(input: InputStream, target: java.io.File, max: Long): Boolean {
  val buf = ByteArray(64 * 1024)
  var total = 0L
  target.outputStream().use { out ->
    while (true) {
      val n = input.read(buf)
      if (n < 0) break
      total += n
      if (total > max) return false
      out.write(buf, 0, n)
    }
  }
  return true
}

internal fun readCapped(input: InputStream, max: Long): ByteArray? {
  val out = java.io.ByteArrayOutputStream()
  val buf = ByteArray(64 * 1024)
  var total = 0L
  while (true) {
    val n = input.read(buf)
    if (n < 0) break
    total += n
    if (total > max) return null
    out.write(buf, 0, n)
  }
  return out.toByteArray()
}

/**
 * [device]'s screen written as the first version of its RC stream, before a stream asks: a viewer's
 * stream then starts with it rather than waiting on the device. Nothing when a version is there.
 */
private fun prewarmRemoteDisplay(
  sessions: SimulatorSessions,
  session: SimulatorSessions.Session,
  device: SimulatorDevice,
) {
  if (session.stage != SimulatorStage.LIVE) return
  val display =
    session.remoteDisplays.computeIfAbsent(device) {
      SimulatorRemoteDisplay(SimulatorRemoteDisplay.imagePrefix(session, device))
    }
  runCatching { display.prewarm(liveDisplayList(sessions, session, device)) }
}

/**
 * The device's live `displayList` frames, from scratch when `reset`: a [SimulatorRemoteDisplay]'s.
 */
private fun liveDisplayList(
  sessions: SimulatorSessions,
  session: SimulatorSessions.Session,
  device: SimulatorDevice,
): (reset: Boolean) -> JsonObject? = { reset ->
  val command =
    JsonObject(mapOf("cmd" to JsonPrimitive("displayList"), "reset" to JsonPrimitive(reset)))
  sessions.command(session, SimulatorControlPolicy.Decision.Allowed("displayList", device, command))
    as? JsonObject
}
