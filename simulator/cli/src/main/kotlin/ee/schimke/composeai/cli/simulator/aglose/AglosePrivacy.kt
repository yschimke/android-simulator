package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.simulator.privacy.PrivacyCanaries
import ee.schimke.composeai.simulator.privacy.SdkAttribution
import java.io.File
import java.net.URI
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import org.json.JSONObject

/**
 * The control channel's `privacy` (`--privacy-canaries`): what reads personal data, from our
 * plugin's `reads`, and where the device's marked values go, found in what apksim lists of the
 * network, in the log and in the app's files. The simulator's own audit is `PrivacyAudit`; the
 * marked values and whose SDK is whose are one code for both.
 *
 * Requests are looked through as they end, the rest when it is asked; what is new is told as
 * `privacy` events.
 */
internal class AglosePrivacy(
  /** `--privacy-canaries`: the launch has [options]. */
  private val enabled: Boolean,
  /** The device is where the person's own `--location` puts it, so its place is not followed. */
  private val ownPlace: Boolean,
  private val event: (JsonObject) -> Unit,
  private val http: () -> AgloseHttp,
  private val files: AgloseFiles,
  apk: () -> File?,
  private val app: () -> AgloseApp,
) {
  private val canaries = PrivacyCanaries.defaults()
  private val attribution by lazy { SdkAttribution.fromApk(apk()) }

  /**
   * Holds [egress], [trackers] and [calls], which the thread that reads the requests adds to. That
   * one has [AgloseHttp]'s lock too, so nothing asks for requests while holding this.
   */
  private val lock = Any()

  /** What was found, each once, by what tells it from another. */
  private val accesses = LinkedHashMap<String, JsonObject>()
  private val egress = LinkedHashMap<String, JsonObject>()
  private val trackers = LinkedHashMap<String, JsonObject>()
  /** The first call to each host before and after the consent, for hosts that are named later. */
  private val calls = LinkedHashMap<String, Call>()
  private val log = ArrayDeque<AgloseApp.LogLine>()
  @Volatile private var consentMs: Long? = null
  private var consentLabel: String? = null

  /**
   * The app was started, [fresh] without the data that has its user's consent. A build whose
   * plugins hear of no calls says so, rather than find nothing.
   */
  fun started(fresh: Boolean) {
    if (fresh) {
      consentMs = null
      consentLabel = null
    }
    if (!enabled) return
    app().command("reads")
    val pkg = app().info().packageName
    http().onRequest = { sent(it, pkg) }
  }

  fun logged(line: AgloseApp.LogLine) {
    if (!enabled) return
    synchronized(log) {
      if (log.size == LOG_LINES) log.removeFirst()
      log += line
    }
  }

  fun handle(request: JsonObject): JsonObject {
    require(request["canaries"].let { it == null || it == JsonPrimitive(enabled) }) {
      "privacy: the marked values are on the device from a launch with $FLAG on; `canaries` cannot change them"
    }
    if (request.boolean("clear") == true) clear()
    if (request.boolean("scan") == true && enabled) scan()
    if (request.boolean("consentGranted") == true) {
      // What came before is found as such however late it is looked for, but for files.
      if (enabled) scan()
      consentMs = System.currentTimeMillis()
      consentLabel = request.string("consentLabel")
    }
    return snapshot(hosts(request, "allowHosts"), hosts(request, "extraTrackerHosts"))
  }

  private fun clear() {
    if (enabled) {
      app().command("reads clear")
      http().catchUp()
    }
    synchronized(log) { log.clear() }
    accesses.clear()
    synchronized(lock) {
      egress.clear()
      trackers.clear()
      calls.clear()
    }
    consentMs = null
    consentLabel = null
  }

  private fun scan() {
    val pkg = app().info().packageName
    reads(pkg)
    http().catchUp()
    val self = attribution.attributeFrames(emptyList(), pkg)
    val lines = synchronized(log) { log.toList().also { log.clear() } }
    for (line in lines) {
      for (match in canaries.scanText("${line.tag}: ${line.message}")) {
        left("log", "logcat/${line.tag}", match, self, line.time.toEpochMilli())
      }
    }
    for (file in files.kept(MAX_FILE)) {
      val bytes = runCatching { file.readBytes() }.getOrNull() ?: continue // The app deleted it.
      for (match in canaries.scanBytes(bytes, null)) {
        left("file", file.path, match, self, System.currentTimeMillis())
      }
    }
  }

  private fun reads(pkg: String) {
    val answer = Json.parseToJsonElement(app().command("reads")).jsonObject
    for (read in answer.getValue("reads").jsonArray.map { it.jsonObject }) {
      val stack = read.getValue("stack").jsonArray.map { it.jsonPrimitive.content }
      val (category, safety) = CATEGORIES[read.string("data")] ?: ("other" to "Other")
      val at = read.long("firstMs")
      val record = buildJsonObject {
        put("timestampMs", at)
        put("api", read.string("api"))
        put("category", category)
        put("dataSafetyCategory", safety)
        read.string("detail")?.let { put("detail", it) }
        put("count", read.long("count"))
        put("sdk", attribution.attributeFrames(stack, pkg).toJson().kotlin())
        put("stack", JsonArray(stack.map(::JsonPrimitive)))
        put("beforeConsent", before(at))
      }
      val key = listOf(read.string("api"), read.string("detail"), stack).joinToString("|")
      // A later look has the same read with a higher count.
      val known = accesses.put(key, record.keeping(accesses[key]))
      if (known == null) tell("access", record)
    }
  }

  /** A request without its headers and body, which are not kept once they were looked through. */
  private class Call(val at: Long, val method: String, val url: String)

  private fun sent(request: AgloseHttp.Request, pkg: String) {
    val host = hostOf(request.url)
    val call = Call(request.at, request.method, request.url)
    synchronized(lock) { calls.putIfAbsent("$host|${before(request.at)}", call) }
    val tracker = SdkAttribution.trackerSdkForHost(host)
    // apksim does not say which code sent it, so only a known host names an SDK.
    val sdk =
      if (tracker != null) attribution.attributeByPrefix(tracker, tracker, "analytics")
      else attribution.attributeFrames(emptyList(), pkg)
    if (tracker != null) {
      val key = "$host|${before(request.at)}"
      val record = tracked(call, host, sdk.toJson().kotlin())
      if (synchronized(lock) { trackers.putIfAbsent(key, record) } == null) tell("tracker", record)
    }
    val encoding = request.headers.find { it.first.equals("Content-Encoding", true) }?.second
    val found =
      canaries.scanText(request.url) +
        request.headers.flatMap { (name, value) -> canaries.scanText("$name: $value") } +
        canaries.scanBytes(request.body, encoding)
    found.forEach { left("http", host ?: request.url, it, sdk, request.at) }
  }

  private fun tracked(request: Call, host: String?, sdk: JsonElement) = buildJsonObject {
    put("timestampMs", request.at)
    put("channel", "http")
    put("destination", host)
    put("detail", "${request.method} ${request.url}")
    put("sdk", sdk)
    put("stack", JsonArray(emptyList()))
    put("beforeConsent", before(request.at))
  }

  private fun left(
    channel: String,
    destination: String,
    match: PrivacyCanaries.Match,
    sdk: SdkAttribution.SdkInfo,
    at: Long,
  ) {
    val canary = match.canary()
    val encoding = match.encoding()
    val how = if (encoding == "raw") "" else " ($encoding)"
    val record = buildJsonObject {
      put("timestampMs", at)
      put("channel", channel)
      put("destination", destination)
      put("canaryId", canary.id())
      put("dataSafetyCategory", canary.dataSafetyCategory())
      put("dataType", canary.dataType())
      put("encoding", encoding)
      put("excerpt", match.excerpt())
      put("summary", "${sdk.id()} sent ${canary.dataType()}$how via $channel to $destination")
      put("sdk", sdk.toJson().kotlin())
      put("stack", JsonArray(emptyList()))
      put("beforeConsent", before(at))
    }
    // Requests come as they end, so one from before the consent can follow one from after it. When
    // a log line or file is found says less, and once is enough for those.
    val early = channel == "http" && before(at)
    val key = listOf(channel, destination, canary.id(), encoding, sdk.id(), early).joinToString("|")
    if (synchronized(lock) { egress.putIfAbsent(key, record) } == null) tell("egress", record)
  }

  private fun tell(kind: String, record: JsonObject) =
    event(
      JsonObject(
        mapOf("event" to JsonPrimitive("privacy"), "kind" to JsonPrimitive(kind)) + record,
      ),
    )

  private fun before(at: Long): Boolean = consentMs.let { it == null || at <= it }

  /** What the app sent, or asked a tracker, before the consent. */
  private fun violations(allow: Set<String>, extra: Set<String>): List<JsonObject> {
    fun early(records: Collection<JsonObject>, type: String) =
      records
        .filter { it.boolean("beforeConsent") == true && !within(it.string("destination"), allow) }
        .map { JsonObject(it + ("violationType" to JsonPrimitive(type))) }
    val (egress, trackers, calls) =
      synchronized(lock) {
        Triple(egress.values.toList(), trackers.values.toList(), calls.values.toList())
      }
    val sent = egress.filter { it.string("channel") == "http" }
    val more =
      calls
        .filter { hostOf(it.url).let { h -> within(h, extra) && !SdkAttribution.isTrackerHost(h) } }
        .map {
          val host = hostOf(it.url)
          tracked(
            it,
            host,
            attribution.attributeByPrefix(host, host, "analytics").toJson().kotlin(),
          )
        }
    return early(sent, "canary_egress") + early(trackers + more, "tracker_call")
  }

  private fun snapshot(allow: Set<String>, extra: Set<String>) = buildJsonObject {
    put("enabled", enabled)
    put("canariesSeeded", enabled)
    put("package", app().info().packageName)
    if (enabled) put("canaries", seeded())
    put("consentGranted", consentMs != null)
    consentLabel?.let { put("consentLabel", it) }
    put("accesses", JsonArray(accesses.values.toList()))
    put("egress", JsonArray(synchronized(lock) { egress.values.toList() }))
    put("trackerCalls", JsonArray(synchronized(lock) { trackers.values.toList() }))
    put("preConsentViolations", JsonArray(violations(allow, extra)))
    put("apkLibraries", JsonArray(attribution.apkLibraries().map { it.toJson().kotlin() }))
    val limits = if (ownPlace) listOf(OWN_PLACE) + LIMITATIONS else LIMITATIONS
    put("limitations", JsonArray(limits.map(::JsonPrimitive)))
  }

  /** The values that this device has. */
  private fun seeded(): JsonObject {
    val ids = if (ownPlace) SEEDED - PLACE_IDS else SEEDED
    val keys = if (ownPlace) SEEDED_KEYS - PLACE_KEYS else SEEDED_KEYS
    val all = canaries.toJson().kotlin().jsonObject
    val items = all.getValue("items").jsonArray.filter { it.jsonObject.string("id") in ids }
    return JsonObject(all.filterKeys { it in keys } + ("items" to JsonArray(items)))
  }

  companion object {
    const val FLAG = "--privacy-canaries"

    const val PLUGIN = "privacy"

    /** Of its own, as the marked id and the text on the clipboard would stay for later launches. */
    const val DATA_SLOTS = "simulatorprivacy"

    val FIELDS =
      mapOf(
        "privacy" to
          setOf("scan", "canaries", "consentGranted", "consentLabel", "clear") +
            setOf("allowHosts", "extraTrackerHosts"),
      )

    /** What a launch gets for it, besides the plugin; [place] is the person's own `--location`. */
    fun options(place: Boolean): List<String> {
      val marked = PrivacyCanaries.defaults()
      return listOf("android-id=${marked.androidId}", "clipboard=${marked.clipboard}").flatMap {
        listOf(AgloseBridge.PLUGIN_OPTION, "$PLUGIN.$it")
      } + if (place) emptyList() else listOf("--location", "${marked.latitude},${marked.longitude}")
    }

    private const val LOG_LINES = 20_000
    private const val MAX_FILE = 512L * 1024
    private val PLACE_IDS = setOf("location_lat", "location_lng")
    private val PLACE_KEYS = setOf("latitude", "longitude")
    private val SEEDED = setOf("android_id", "clipboard") + PLACE_IDS
    private val SEEDED_KEYS = setOf("androidId", "clipboard") + PLACE_KEYS

    /** Our plugin's kinds of data, as the simulator's audit and the Data Safety form name them. */
    private val CATEGORIES =
      mapOf(
        "phone number" to ("phone_number" to "Personal info"),
        "device id" to ("device_id" to "Device or other IDs"),
        "SIM id" to ("device_id" to "Device or other IDs"),
        "accounts" to ("accounts" to "Personal info"),
        "clipboard" to ("clipboard" to "Personal info"),
        "location" to ("location" to "Location"),
        "installed apps" to ("installed_apps" to "App info and performance"),
        "contacts" to ("contacts" to "Contacts"),
        "calendar" to ("calendar" to "Calendar"),
        "call log" to ("call_log" to "Personal info"),
        "messages" to ("messages" to "Messages"),
      )

    private const val OWN_PLACE =
      "This launch has a `--location` of its own, which is not a marked value: a location that leaves the device is not found."

    val LIMITATIONS =
      listOf(
        "On the aglose backend the device has a marked Android ID, clipboard text and location. It has no account, phone number, IMEI, contacts, advertising ID or shared file of its own, so none can be seen leaving.",
        "The marked Android ID and clipboard text are there from before the content providers and `Application.onCreate`. What `attachBaseContext` read was still the device's own value, so it is not seen leaving; the read itself is listed.",
        "Which code sent a request is not known there: it is put down to the app, or to the SDK of a known tracker's host.",
        "A request that got no connection counts by its host alone, as what it would have sent is not known, and one that a proxy refused may not be listed: without a network, answer the hosts with `http` routes.",
        "Values in credential headers are redacted before they are looked at, and bodies are read up to 256 KB. Requests to localhost, intents to other apps, and Google's and Firebase's SDKs that the simulator answers itself are not looked at.",
        "Reads by native code, by reflection on hidden methods, or through Play services (its location client) are not listed.",
        "Payloads with custom encryption or encoding are not matched, and what was not opened during this run is not observed.",
      )

    private fun JSONObject.kotlin(): JsonElement = Json.parseToJsonElement(toString())

    private fun JsonObject.long(key: String): Long = this[key]?.jsonPrimitive?.longOrNull ?: 0

    /** This record, but before the consent if it was when first seen. */
    private fun JsonObject.keeping(first: JsonObject?): JsonObject =
      if (first == null) this
      else JsonObject(this + ("beforeConsent" to first.getValue("beforeConsent")))

    /** A connection's and a lookup's is no URL: `host:443` and `host`. */
    private fun hostOf(url: String): String? = runCatching {
      URI(if ("://" in url) url else "tcp://$url").host
    }
      .getOrNull()

    private fun hosts(request: JsonObject, key: String) =
      request.strings(key).map { it.lowercase() }.toSet()

    private fun within(host: String?, hosts: Set<String>): Boolean {
      val lower = host?.lowercase() ?: return false
      return hosts.any { lower == it || lower.endsWith(".$it") }
    }
  }
}
