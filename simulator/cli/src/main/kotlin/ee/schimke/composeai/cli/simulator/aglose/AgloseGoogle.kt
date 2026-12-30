package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.util.zip.ZipFile
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Google Play services and the Play Store: purchases, updates and reviews, Maps, the code scanner,
 * accounts, passkeys, Google Pay, Cast, Nearby Connections, Home, ads, SMS codes, location, Block
 * Store, the install referrer and push messages. Our plugin [PLUGIN] answers Google's own clients
 * in the app, on an apksim build that has what the plugin asks of it.
 *
 * Every reply has apksim's own words as `status`, beside what of them has a field here.
 */
internal class AgloseGoogle(private val enabled: Boolean, private val app: () -> AgloseApp) {
  private val location = AgloseGmsLocation(app)
  private val cast = AgloseCast(app)
  private val nearby = AgloseNearby(app)
  private val home = AgloseHome(app)
  private val credentials = AgloseCredentials(app)

  /**
   * After each start: what apksim shows a sheet for goes through at once, as the simulator has it.
   */
  fun started() {
    updates.clear()
    location.started()
    if (!enabled) return
    (DEFAULTS + ACCOUNTS).forEach(::act)
    try {
      PAY.forEach(::act)
    } catch (_: AgloseCommandFailed) {
      // A build from before Google Pay: `pay` says so when it is asked.
    }
    try {
      nearby.started()
    } catch (_: AgloseCommandFailed) {
      // As before, for Nearby Connections.
    }
    try {
      home.started()
    } catch (_: AgloseCommandFailed) {
      // As before, for Google Home.
    }
  }

  fun handle(cmd: String, request: JsonObject): JsonObject {
    // A message goes through apksim's own `push` without the plugin.
    require(enabled || cmd == "firebase") {
      "$cmd: this apksim build has no Play services; name one with ${AgloseBridge.LAUNCHER_ENV}"
    }
    return when (cmd) {
      "billing" -> billing(request)
      "playCore" -> playCore(request)
      "maps" -> maps(request)
      "scanner" -> scanner(request)
      "auth" -> auth(request)
      "passkeys" -> passkeys(request)
      "restoreCredential" -> restoreCredential(request)
      "ads" -> ads(request)
      "pay" -> pay(request)
      "blockstore" -> blockstore(request)
      "sms" -> sms(request)
      "gmsLocation" -> location.handle(request)
      "cast" -> cast.handle(request)
      "nearby" -> nearby.handle(request)
      "gmsHome" -> home.handle(request)
      "credentials" -> credentials.handle(request)
      "referrer" -> {
        request.string("referrer")?.let { act("referrer ${token("referrer", it)}") }
        buildJsonObject { put("referrer", act("referrer")) }
      }
      "firebase" -> firebase(request)
      else -> error("unreachable: $cmd")
    }
  }

  private fun billing(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null -> {}
      "addProduct" -> act("billing product ${product(request)}")
      "grant" -> {
        val type = request.string("type")?.let { " " + token("type", it) }.orEmpty()
        act("billing grant ${productId(request)}$type")
      }
      "revoke" -> act("billing revoke ${productId(request)}")
      else -> unsupported("billing", action, "addProduct, grant or revoke")
    }
    request.boolean("available")?.let { act("billing available ${if (it) "on" else "off"}") }
    request.string("outcome")?.let {
      act("billing purchase ${choice("billing", "outcome", it, PURCHASES)}")
    }
    val status = act("billing")
    val (available, outcome, _, purchases) =
      BILLING.matchEntire(status)?.destructured ?: return status(status)
    return buildJsonObject {
      put("available", available == "on")
      put("purchaseOutcome", PURCHASES.entries.firstOrNull { it.value == outcome }?.key ?: outcome)
      put(
        "purchases",
        JsonArray(
          purchases.split(", ").filter(String::isNotEmpty).map {
            val (ids, state) = it.split(' ', limit = 2)
            buildJsonObject {
              put("productId", ids.substringBefore(','))
              put("purchaseState", if (state == "pending") "pending" else "purchased")
              put("acknowledged", state == "acknowledged")
            }
          },
        ),
      )
      put("status", status)
    }
  }

  private fun productId(request: JsonObject) = token("productId", request.required("productId"))

  private fun product(request: JsonObject): JsonObject = buildJsonObject {
    put("id", productId(request))
    PRODUCT.forEach { (ours, theirs) -> request[ours]?.let { put(theirs, it) } }
  }

  /** The last update described: apksim takes all of it at once, and a request may change a part. */
  private val updates = mutableMapOf<String, JsonPrimitive>()

  private fun playCore(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null -> {}
      "clear" -> {
        updates.clear()
        act("update none")
        DEFAULTS.filterNot { it.startsWith("billing") }.forEach(::act)
      }
      else -> unsupported("playCore", action, "clear")
    }
    val changed = request.filterKeys { it in UPDATE }
    if (request.boolean("updateAvailable") == false) {
      updates.clear()
      act("update none")
    } else if (changed.isNotEmpty() || request.boolean("updateAvailable") == true) {
      changed.forEach { (key, value) -> updates[key] = value.jsonPrimitive }
      act("update available ${update()}")
    }
    request.string("updateFlowOutcome")?.let {
      act("update flow ${choice("playCore", "updateFlowOutcome", it, UPDATE_FLOWS)}")
    }
    val bytes = (request["bytesDownloaded"] as? JsonPrimitive)?.longOrNull
    val status = request.string("installStatus") ?: bytes?.let { "downloading" }
    status?.lowercase()?.let {
      act("update status $it${if (it == "downloading" && bytes != null) " $bytes" else ""}")
    }
    request.string("reviewOutcome")?.let {
      act("review flow ${choice("playCore", "reviewOutcome", it, REVIEWS)}")
    }
    val review = act("review")
    return buildJsonObject {
      put("status", act("update"))
      put("review", review)
      Regex("launched=(\\d+)").find(review)?.let { put("reviewPromptCount", it.int(1)) }
    }
  }

  private fun update(): String {
    val code =
      requireNotNull(updates["availableVersionCode"]) {
        "playCore: `availableVersionCode` is required for an update"
      }
    val flexible = updates["allowFlexible"]?.content != "false"
    val immediate = updates["allowImmediate"]?.content != "false"
    require(flexible || immediate) {
      "playCore: the aglose backend's update allows a flexible flow, an immediate one, or both"
    }
    return listOfNotNull(
        code.content,
        if (!immediate) "flexible" else if (!flexible) "immediate" else null,
        updates["priority"]?.let { "priority=${it.content}" },
        updates["stalenessDays"]?.let { "staleness=${it.content}" },
        updates["totalBytesToDownload"]?.let { "size=${it.content}" },
      )
      .joinToString(" ")
  }

  private fun maps(request: JsonObject): JsonObject {
    val lat = request.number("lat")
    val lng = request.number("lng") ?: request.number("lon")
    require((lat == null) == (lng == null)) { "maps: `lat` and `lng` go together" }
    when (val action = request.string("action")) {
      null -> {
        val zoom = request.number("zoom")
        val at = lat?.let { "$it,$lng" } ?: zoom?.let { camera(act("map"))?.let { c -> c.at } }
        if (at != null) act("map camera $at${zoom?.let { " $it" }.orEmpty()}")
      }
      "tap" -> act("map tap ${lat ?: request.required("lat")},$lng")
      "tapMarker" -> act("map marker ${line("title", request.required("title"))}")
      else -> unsupported("maps", action, "tap or tapMarker")
    }
    val status = act("map")
    val camera = camera(status) ?: return status(status)
    return buildJsonObject {
      put(
        "camera",
        buildJsonObject {
          val (lat, lng) = camera.at.split(',')
          put("lat", lat.toDouble())
          put("lng", lng.toDouble())
          put("zoom", camera.zoom)
        },
      )
      put(
        "markers",
        // apksim says where on the map's view one is drawn, not its place on the ground.
        JsonArray(
          MARKER.findAll(status.substringAfter(" markers=[")).toList().map {
            buildJsonObject {
              put("title", it.groupValues[1])
              put("x", it.int(2))
              put("y", it.int(3))
              put("visible", it.groupValues[4].isEmpty())
            }
          },
        ),
      )
      put("status", status)
    }
  }

  private class Camera(val at: String, val zoom: Double)

  private fun camera(status: String): Camera? =
    CAMERA.find(status)?.let { Camera(it.groupValues[1], it.groupValues[2].toDouble()) }

  private fun scanner(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null -> {}
      "scanBarcode" -> {
        // QR_CODE is apksim's "qr", CODE_128 its "code128".
        val name = token("format", request.string("format") ?: "qr")
        val format = name.lowercase().replace("_", "").removeSuffix("code")
        act("scan code format=$format ${line("value", request.required("value"))}")
      }
      else -> unsupported("scanner", action, "scanBarcode")
    }
    request.string("barcodeOutcome")?.let {
      require(it.startsWith("cancel", ignoreCase = true)) {
        "scanner: the aglose backend's `barcodeOutcome` is canceled, not $it"
      }
      act("scan cancel")
    }
    val status = act("scan")
    return buildJsonObject {
      Regex("scans=(\\d+)").find(status)?.let { put("scanCount", it.int(1)) }
      put("status", status)
    }
  }

  /** The device's Google accounts, the first of them the current one, and the code in a text. */
  private fun auth(request: JsonObject): JsonObject {
    val action = request.string("action")
    val email = request.string("email")?.let { token("email", it) }
    val before = accounts(act("google"))
    var delivered: String? = null
    when (action) {
      null,
      "signIn",
      "selectAccount" -> {
        require(email != null || action != "selectAccount") { "auth: `email` is required" }
        require(action != "selectAccount" || email in before) {
          "auth: the device has no account $email"
        }
        if (email != null) accounts(listOf(email) + before)
        else if (action == "signIn" && before.isEmpty()) accounts(listOf(ACCOUNT))
      }
      "addAccount" -> accounts(before + token("email", request.required("email")))
      "removeAccount" -> accounts(before - request.required("email"))
      "signOut" -> accounts(emptyList())
      "clear" -> ACCOUNTS.forEach(::act)
      "sms" -> delivered = act("sms $SMS_SENDER ${line("message", request.required("message"))}")
      else ->
        unsupported(
          "auth",
          action,
          "signIn, signOut, addAccount, removeAccount, selectAccount, sms or clear",
        )
    }
    require(request["message"] == null || action == "sms") { "auth: `message` is `sms`'s" }
    request.string("picker")?.let { act("google choose ${choice("auth", "picker", it, PICKERS)}") }
    val status = act("google")
    val sms = act("sms")
    val accounts = accounts(status)
    val signedIn = status.substringAfter(" signed-in=", "none")
    return buildJsonObject {
      put("signedIn", accounts.isNotEmpty())
      accounts.firstOrNull()?.let { put("email", it) }
      put("accounts", JsonArray(accounts.map { buildJsonObject { put("email", it) } }))
      put("appSignedIn", signedIn != "none")
      if (signedIn != "none") put("appAccount", signedIn)
      val choice = status.substringAfter(" choose=", "").substringBefore(' ')
      put("picker", PICKERS.entries.firstOrNull { it.value == choice }?.key ?: choice)
      put("smsRetrieverActive", "retriever=true" in sms || "consent=true" in sms)
      delivered?.let { put("delivered", it) }
      put("status", "$status $sms")
    }
  }

  private fun accounts(status: String): List<String> =
    status.substringAfter("accounts=[", "").substringBefore(']').split(", ").filter {
      it.isNotEmpty()
    }

  private fun accounts(emails: List<String>) {
    act("google accounts ${emails.distinct().joinToString(" ").ifEmpty { "none" }}")
  }

  /** Google Password Manager's passkeys, of the current account. */
  private fun passkeys(request: JsonObject): JsonObject {
    if (request.boolean("clear") == true) act("google passkeys clear")
    val added =
      (request["add"] as? JsonObject)?.let { add ->
        val other = add.keys - setOf("rpId", "userId", "userName")
        require(other.isEmpty()) { "passkeys: the aglose backend's `add` has no ${other.first()}" }
        val user = token("userName", add.string("userName") ?: "user")
        val id = add.string("userId")?.let { " " + token("userId", it) }.orEmpty()
        act("google passkeys add ${token("rpId", add.required("rpId"))} $user$id")
          .removePrefix("ok ")
      }
    val status = act("google passkeys")
    return buildJsonObject {
      put("passkeys", JsonArray(passkeys(status.removePrefix("passkeys=[").removeSuffix("]"))))
      added?.let {
        val key = passkeys(it.substringBefore(" public-key=")).single()
        put(
          "added",
          JsonObject(key + ("publicKey" to JsonPrimitive(it.substringAfter("public-key=")))),
        )
      }
      put("status", status)
    }
  }

  private fun passkeys(text: String): List<JsonObject> =
    PASSKEY.findAll(text).toList().map {
      val (user, rpId, id, userId) = it.destructured
      buildJsonObject {
        put("credentialId", id)
        put("rpId", rpId)
        put("userId", userId)
        put("userName", user)
      }
    }

  private fun restoreCredential(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null,
      "state" -> {}
      "clear" -> act("google restore-key clear")
      else -> unsupported("restoreCredential", action, "state or clear")
    }
    val status = act("google restore-key")
    val key = RESTORE_KEY.matchEntire(status)?.destructured ?: return status(status)
    val (id, rpId, userId, blob) = key
    return buildJsonObject {
      put("credentialId", id)
      put("rpId", rpId)
      put("userId", userId)
      put("largeBlobBytes", blob.toInt())
      put("status", status)
    }
  }

  private fun ads(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null,
      "state" -> {}
      "clear" -> {
        act("ads load ok")
        act("ads show ask")
      }
      else -> unsupported("ads", action, "state or clear")
    }
    val before = AD_LOADS.indexOf(load(act("ads")))
    val code = (request["errorCode"] as? JsonPrimitive)?.let { it.content.toIntOrNull() ?: -1 }
    require(code == null || code in AD_LOADS.indices) {
      "ads: `errorCode` is 0 (internal), 1 (invalid request), 2 (network) or 3 (no fill)"
    }
    when (val outcome = request.string("adOutcome")?.lowercase()) {
      "ok" -> act("ads load ok")
      "error" -> act("ads load ${AD_LOADS[code ?: NO_FILL]}")
      null ->
        if (code != null) {
          require(before >= 0) { "ads: `errorCode` goes with `adOutcome` error" }
          act("ads load ${AD_LOADS[code]}")
        }
      else -> throw IllegalArgumentException("ads: `adOutcome` is ok or error, not $outcome")
    }
    val status = act("ads")
    val failure = AD_LOADS.indexOf(load(status))
    return buildJsonObject {
      put("initialized", "initialized=true" in status)
      put("adOutcome", if (failure < 0) "ok" else "error")
      if (failure >= 0) put("errorCode", failure)
      put("status", status)
    }
  }

  /** Google Pay's sheet and card, and saving passes to Google Wallet. */
  private fun pay(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null -> {}
      "clear" -> PAY.forEach(::act)
      else -> unsupported("pay", action, "clear")
    }
    request.boolean("readyToPay")?.let { act("pay ready ${if (it) "on" else "off"}") }
    request.string("outcome")?.let { act("pay sheet ${choice("pay", "outcome", it, PAYMENTS)}") }
    request.string("savePassesOutcome")?.let {
      act("pay passes ${choice("pay", "savePassesOutcome", it, PASSES)}")
    }
    request.boolean("payApiAvailable")?.let { act("pay passes ${if (it) "on" else "off"}") }
    val network = request.string("cardNetwork")
    val last4 = request.string("cardLast4")
    if (network != null || last4 != null) {
      val card = network ?: PAY_STATUS.find(act("pay"))?.groupValues?.get(3) ?: "VISA"
      act(
        "pay card ${token("cardNetwork", card)}${last4?.let { " " + token("cardLast4", it) }.orEmpty()}",
      )
    }
    request.string("paymentToken")?.let { act("pay token ${line("paymentToken", it)}") }
    val status = act("pay")
    val now = PAY_STATUS.matchEntire(status)?.destructured ?: return status(status)
    val (ready, sheet, cardNetwork, cardLast4, token, paid, passes, saved) = now
    return buildJsonObject {
      put("readyToPay", ready == "on")
      put("payApiAvailable", passes != "off")
      put("outcome", PAYMENTS.entries.firstOrNull { it.value == sheet }?.key ?: sheet)
      put("cardNetwork", cardNetwork)
      put("cardLast4", cardLast4)
      if (token != "default") put("paymentToken", token)
      if (passes != "off") {
        put("savePassesOutcome", PASSES.entries.firstOrNull { it.value == passes }?.key ?: passes)
      }
      put("payments", paid.toInt())
      put("savedPassesCount", saved.split(", ").count(String::isNotEmpty))
      put("status", status)
    }
  }

  private fun load(status: String) = status.substringAfter(" load=", "").substringBefore(' ')

  private fun blockstore(request: JsonObject): JsonObject {
    when (val action = request.string("action")) {
      null,
      "state" -> {}
      "put" -> {
        val key = request.string("key") ?: "default"
        act("blockstore put ${token("key", key)} ${line("value", request.required("value"))}")
      }
      "clear" -> act("blockstore clear")
      else -> unsupported("blockstore", action, "state, put or clear")
    }
    return status(act("blockstore"))
  }

  /**
   * A text message, for Play services' SMS Retriever and User Consent alone: apksim's telephony
   * brings the app none, so one nobody there waits for is refused.
   */
  private fun sms(request: JsonObject): JsonObject {
    val from = token("from", request.string("from") ?: SMS_SENDER)
    val told =
      request.string("body")?.let {
        try {
          act("sms $from ${line("body", it)}")
        } catch (e: AgloseCommandFailed) {
          throw AgloseCommandFailed(
            "sms: only Play services hears a message on the aglose backend, and it passed this " +
              "one to nobody (${e.message})",
          )
        }
      }
    return buildJsonObject {
      told?.let { put("playServices", it) }
      put("status", act("sms"))
    }
  }

  private fun firebase(request: JsonObject): JsonObject {
    request.boolean("authEmulator")?.let { AgloseFirebase.turn(app(), it) }
    return when (val action = request.string("action")) {
      null,
      "status" -> AgloseFirebase.status(app())
      "authListUsers" -> AgloseFirebase.users(app())
      // Only the plugin gives the app's client a token.
      "fcmToken" ->
        buildJsonObject {
          if (enabled) act("fcm token").takeIf { it != "none" }?.let { put("token", it) }
        }
      "fcmSend" -> {
        val notification = request["notification"] as? JsonObject
        val message = buildJsonObject {
          request["data"]?.let { put("data", it) }
          notification?.let {
            put(
              "notification",
              JsonObject(it.mapKeys { (key, _) -> NOTIFICATION[key] ?: key }),
            )
          }
        }
        buildJsonObject {
          put("delivered", true)
          put("status", if (enabled) act("fcm $message") else app().command("push $message"))
        }
      }
      else -> unsupported("firebase", action, "status, authListUsers, fcmSend or fcmToken")
    }
  }

  private fun status(status: String) = buildJsonObject { put("status", status) }

  private fun unsupported(cmd: String, action: String, supported: String): Nothing =
    throw IllegalArgumentException("$cmd: the aglose backend's `action` is $supported, not $action")

  private fun choice(cmd: String, field: String, value: String, of: Map<String, String>): String =
    of[value.lowercase()]
      ?: throw IllegalArgumentException(
        "$cmd: the aglose backend's `$field` is ${of.keys.joinToString()}, not $value",
      )

  /** A word of apksim's command line, which is one line split at its spaces. */
  private fun token(field: String, value: String): String {
    require(value.isNotEmpty() && value.none(Char::isWhitespace)) {
      "the aglose backend takes no spaces in `$field`"
    }
    return value
  }

  private fun line(field: String, value: String): String {
    require(value.isNotBlank() && value.none { it == '\n' || it == '\r' }) {
      "the aglose backend takes one line of text in `$field`"
    }
    return value
  }

  private fun act(line: String): String = app().play(line)

  private fun MatchResult.int(group: Int) = groupValues[group].toInt()

  companion object {
    /** [line], a command of [PLUGIN]'s, in apksim's form for a plugin's. */
    fun AgloseApp.play(line: String): String = command("plugin $PLUGIN $line")

    /** Our plugin for all of Google's services but the Wearable Data Layer. */
    const val PLUGIN = "play-services"
    /** apksim's option for the Wearable Data Layer, which is its own. */
    const val WEARABLE = "--experimental-gms-wearable"

    /** Whether an apksim build can run [PLUGIN]: `callAs` came with the last of what it needs. */
    fun available(launcher: File): Boolean = runCatching {
      ZipFile(File(launcher.canonicalFile.parentFile, "work/apksim.jar")).use { jar ->
        val hooks = jar.getEntry("dev/apksim/plugin/PluginContext.class")
        "callAs" in jar.getInputStream(hooks).readBytes().decodeToString()
      }
    }
      .getOrDefault(false)

    private val DEFAULTS = listOf("billing purchase buy", "update flow accept", "review flow done")
    /** The simulator's own account, which its picker takes without asking. */
    private const val ACCOUNT = "simulator@example.com"
    private val ACCOUNTS = listOf("google accounts $ACCOUNT", "google choose first")
    /** The simulator's own card, which its sheet pays with without asking. */
    private val PAY =
      listOf("pay ready on", "pay sheet ok", "pay card VISA 4242", "pay token default") +
        listOf("pay passes ok")
    private val PICKERS = mapOf("auto" to "first", "ask" to "ask", "cancel" to "cancel")

    /** The commands here, and each one's fields. */
    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "billing" to
          setOf("action", "productId", "available", "outcome", "type", "title", "description") +
            setOf("price", "priceMicros", "currency", "billingPeriod"),
        "playCore" to
          setOf("action", "updateAvailable", "availableVersionCode", "stalenessDays", "priority") +
            setOf("allowFlexible", "allowImmediate", "totalBytesToDownload", "bytesDownloaded") +
            setOf("installStatus", "updateFlowOutcome", "reviewOutcome"),
        "maps" to setOf("action", "lat", "lng", "lon", "zoom", "title"),
        "scanner" to setOf("action", "value", "format", "barcodeOutcome"),
        "auth" to setOf("action", "message", "email", "picker"),
        "passkeys" to setOf("add", "clear"),
        "restoreCredential" to setOf("action"),
        "ads" to setOf("action", "adOutcome", "errorCode"),
        "pay" to
          setOf("action", "readyToPay", "payApiAvailable", "outcome", "savePassesOutcome") +
            setOf("cardNetwork", "cardLast4", "paymentToken"),
        "blockstore" to setOf("action", "key", "value"),
        "referrer" to setOf("referrer"),
        "sms" to setOf("from", "body"),
        "gmsLocation" to AgloseGmsLocation.FIELDS,
        "cast" to AgloseCast.FIELDS,
        "nearby" to AgloseNearby.FIELDS,
        "gmsHome" to AgloseHome.FIELDS,
        "credentials" to AgloseCredentials.FIELDS,
        "firebase" to setOf("action", "data", "notification", "authEmulator"),
      )

    /**
     * The simulator's outcome of the next purchase, and apksim's; the first of two is the reply's.
     */
    private val PURCHASES =
      mapOf(
        "ok" to "buy",
        "approved" to "buy",
        "pending" to "pending",
        "user_canceled" to "cancel",
        "canceled" to "cancel",
        "cancelled" to "cancel",
        "error" to "decline",
        "declined" to "decline",
      )
    /** As [PURCHASES], for the payment sheet; an error's number is Google's. */
    private val PAYMENTS =
      mapOf(
        "ok" to "ok",
        "approved" to "ok",
        "canceled" to "cancel",
        "cancelled" to "cancel",
        "error" to "error 8",
        "declined" to "error 8",
        "developer_error" to "error 10",
      )
    private val PASSES =
      mapOf("ok" to "ok", "canceled" to "cancel", "cancelled" to "cancel", "error" to "error")
    private val UPDATE_FLOWS =
      mapOf("ok" to "accept", "canceled" to "cancel", "cancelled" to "cancel", "error" to "fail")
    private val REVIEWS = mapOf("ok" to "done", "error" to "quota")
    private val PRODUCT =
      mapOf(
        "type" to "type",
        "title" to "title",
        "description" to "description",
        "price" to "price",
        "priceMicros" to "micros",
        "currency" to "currency",
        "billingPeriod" to "period",
      )
    private val UPDATE =
      setOf("availableVersionCode", "stalenessDays", "priority") +
        setOf("allowFlexible", "allowImmediate", "totalBytesToDownload")
    private val NOTIFICATION =
      mapOf("channelId" to "channel_id", "clickAction" to "click_action", "imageUrl" to "image")
    /** As `sms` has it. */
    private const val SMS_SENDER = "+15550100"

    /** Google's error codes of a load that failed, 0 to 3. */
    private val AD_LOADS = listOf("internal", "invalid", "network", "no-fill")
    private const val NO_FILL = 3
    private val PASSKEY = Regex("""(?:^|, )(.*?)@([^@\s]+) id=([\w-]+) user-id=([\w-]+)""")
    private val RESTORE_KEY =
      Regex("""restore-key=([\w-]+) rp-id=(\S+) user-id=([\w-]+) blob=(\d+)""")

    private val BILLING =
      Regex("""available=(on|off) purchase=(\w+) products=(.*) purchases=\[(.*)]""")
    private val PAY_STATUS =
      Regex(
        """ready=(on|off) sheet=(.+?) card=(\S+) (\d+) token=(.*) paid=(\d+) """ +
          """passes=(\w+)(?: \d+)? saved=\[(.*)]""",
      )
    private val CAMERA = Regex("""camera=(-?[\d.]+,-?[\d.]+) zoom=([\d.]+)""")
    private val MARKER = Regex("""(?:^|, )(.*?)@(-?\d+),(-?\d+)( hidden)?(?=, |])""")
  }
}
