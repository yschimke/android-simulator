package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.aglose.AgloseGoogle.Companion.play
import ee.schimke.composeai.cli.simulator.aglose.AglosePanel.Companion.clip
import ee.schimke.composeai.cli.simulator.aglose.AglosePanel.Companion.only
import ee.schimke.composeai.cli.simulator.aglose.AglosePanel.Companion.pressed
import ee.schimke.composeai.cli.simulator.aglose.AglosePanel.Companion.read
import ee.schimke.composeai.simulator.genai.GenAiControlsSpec
import ee.schimke.composeai.simulator.gms.ads.GmsAdsControlsSpec
import ee.schimke.composeai.simulator.gms.auth.GmsAuthControlsSpec
import ee.schimke.composeai.simulator.gms.cast.GmsCastControlsSpec
import ee.schimke.composeai.simulator.gms.home.GmsHomeControlsSpec
import ee.schimke.composeai.simulator.gms.location.GmsLocationControlsSpec
import ee.schimke.composeai.simulator.gms.maps.GmsMapsControlsSpec
import ee.schimke.composeai.simulator.gms.nearby.GmsNearbyControlsSpec
import ee.schimke.composeai.simulator.gms.pay.GmsPayControlsSpec
import ee.schimke.composeai.simulator.gms.scanner.GmsScannerControlsSpec
import ee.schimke.composeai.simulator.gms.utilities.BlockStoreControlsSpec
import ee.schimke.composeai.simulator.gms.utilities.InstallReferrerControlsSpec
import ee.schimke.composeai.simulator.gms.utilities.RestoreCredentialControlsSpec
import ee.schimke.composeai.simulator.play.billing.PlayBillingControlsSpec
import ee.schimke.composeai.simulator.play.core.PlayCoreControlsSpec
import ee.schimke.composeai.simulator.plugin.ControlPanelSpec
import ee.schimke.composeai.simulator.plugin.ControlSpec
import java.util.Locale
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * The panels of Google's services. [refresh] reads all of them with one command, the plugin's
 * `state`, and what a panel shows is what [AgloseGoogle]'s own replies make of it. A change is that
 * command, with the panel's values as its fields, but for what [Panel.change] says otherwise.
 */
internal class AgloseGooglePanels(
  /** Answers one of the bridge's own commands. */
  private val run: (JsonObject) -> JsonObject,
  private val app: () -> AgloseApp,
) {
  /** The plugin's last answer, and what of it the panels need. */
  private var text = ""
  private var used = emptySet<String>()
  private var answers = emptyMap<String, String>()
  private var panels = emptyList<AglosePanel>()

  /** What was set and is not told again by any answer, by the panel's id. */
  private val chosen = mutableMapOf<String, JsonObject>()

  fun started() {
    text = ""
    chosen.clear()
    panels = emptyList()
  }

  /** Whether the app follows the location by Google's client, or has a geofence. */
  fun locates(): Boolean =
    answers["gms-location"]?.let { " updates=0 " !in it || !it.endsWith("geofences=[]") } ?: false

  fun panels(): List<AglosePanel> = panels

  fun refresh() {
    val now = app().play("state")
    if (now == text) return
    val state = Json.parseToJsonElement(now).jsonObject
    text = now
    used = state.strings("used").toSet()
    answers = state.getValue("answers").jsonObject.mapValues { it.value.jsonPrimitive.content }
    panels = ALL.mapNotNull { panel ->
      // One part's fault is not the others'.
      runCatching { described(panel) }.getOrNull()
    }
  }

  /** Answers from [answers], so that no panel needs a command of its own. */
  private inner class Told(private val real: AgloseApp) : AgloseApp by real {
    override fun command(line: String): String =
      answers[line.removePrefix("plugin ${AgloseGoogle.PLUGIN} ")] ?: real.command(line)
  }

  private val told = AgloseGoogle(enabled = true) { Told(app()) }

  private fun described(panel: Panel): AglosePanel? {
    if (panel.part !in answers) return null
    val now =
      if (panel.command == GENAI) Json.parseToJsonElement(answers.getValue(GENAI)).jsonObject
      else told.handle(panel.command, JsonObject(emptyMap()))
    val spec = panel.spec
    return AglosePanel(
      spec,
      active = panel.part in used || panel.active(now, answers.getValue(panel.part)),
      spec.read(now) + panel.values(now) + chosen[spec.id].orEmpty(),
    ) { values ->
      val action = spec.pressed(values)
      if (action == CLEAR || values.boolean("updateAvailable") == false) chosen -= spec.id
      val fields =
        if (action == null) panel.change(JsonObject(now + chosen[spec.id].orEmpty()), values)
        else panel.actions[action]?.invoke(now) ?: listOf(fields("action" to action))
      fields.forEach { run(JsonObject(mapOf("cmd" to JsonPrimitive(panel.command)) + it)) }
      val kept = values.filterKeys { it in panel.kept }
      if (kept.isNotEmpty()) chosen[spec.id] = JsonObject(chosen[spec.id].orEmpty() + kept)
      // What is kept is in no answer, so the panel changes with it alone.
      text = ""
    }
  }

  private class Panel(
    val spec: ControlPanelSpec,
    /** The bridge's command, and the plugin's. */
    val command: String,
    val part: String,
    val active: (JsonObject, String) -> Boolean = { _, _ -> false },
    /** The values that the command's reply does not have under the control's own name. */
    val values: (JsonObject) -> Map<String, Any?> = { emptyMap() },
    /** The controls whose value no reply has. */
    val kept: Set<String> = emptySet(),
    /** The buttons that are not the command's `action` of the same name. */
    val actions: Map<String, (JsonObject) -> List<Map<String, JsonElement>>> = emptyMap(),
    /**
     * The commands' fields, from the reply before with what is [kept], and the values asked for.
     */
    val change: (JsonObject, JsonObject) -> List<Map<String, JsonElement>> = { _, values ->
      listOf(values)
    },
  )

  companion object {
    private const val GENAI = "genai"
    private const val CLEAR = "clear"

    private fun fields(vararg fields: Pair<String, Any>): Map<String, JsonElement> =
      buildJsonObject {
        for ((key, value) in fields) {
          when (value) {
            is Boolean -> put(key, value)
            is Number -> put(key, value)
            else -> put(key, "$value")
          }
        }
      }

    private fun JsonObject.objects(key: String): List<JsonObject> =
      (this[key] as? JsonArray)?.mapNotNull { it as? JsonObject }.orEmpty()

    /** `2: Pixel 8, Tablet`. */
    private fun counted(names: List<String?>, none: String): String =
      if (names.isEmpty()) none else clip("${names.size}: ${names.joinToString()}")

    private fun clock(ms: Double): String {
      val seconds = ms.toLong() / 1000
      return "%d:%02d".format(Locale.ROOT, seconds / 60, seconds % 60)
    }

    private val BILLING =
      Panel(
        only(
          PlayBillingControlsSpec.SPEC,
          "available",
          "outcome",
          "products",
          "purchases",
          CLEAR,
          instead =
            listOf(
              ControlSpec.choice(
                "outcome",
                "Next purchase",
                "ok",
                "pending",
                "user_canceled",
                "error",
              ),
            ),
        ),
        "billing",
        "billing",
        values = { now ->
          val purchases = now.objects("purchases")
          val sold = now.string("status").orEmpty().substringAfter(" products=", "")
          val products = sold.substringBefore(" purchases=")
          mapOf(
            "outcome" to now.string("purchaseOutcome"),
            "products" to
              when {
                products == "any" -> "any the app asks for"
                else -> clip(products.removeSurrounding("[", "]").ifEmpty { "none" })
              },
            "purchases" to
              "${purchases.size} (" +
                "${purchases.count { it.string("purchaseState") == "pending" }} pending, " +
                "${purchases.count { it.boolean("acknowledged") == true }} acknowledged)",
          )
        },
        // Every purchase is taken back.
        actions =
          mapOf(
            CLEAR to
              { now: JsonObject ->
                now.objects("purchases").map {
                  fields("action" to "revoke", "productId" to it.string("productId").orEmpty())
                } + fields("available" to true, "outcome" to "ok")
              },
          ),
      )

    private val AUTH =
      Panel(
        only(
          GmsAuthControlsSpec.SPEC,
          "signedIn",
          "email",
          "accounts",
          "addAccount",
          "removeAccount",
          "picker",
          "account",
          "sms",
          CLEAR,
        ),
        "auth",
        "google",
        values = { now ->
          mapOf(
            "email" to now.string("email").orEmpty(),
            "accounts" to
              now
                .objects("accounts")
                .joinToString { it.string("email").orEmpty() }
                .ifEmpty {
                  "none"
                },
            "account" to (now.string("appAccount") ?: "signed out"),
            "sms" to
              if (now.boolean("smsRetrieverActive") == true) "waiting for an SMS"
              else "not listening",
            // Write-only: an empty box, not the last value sent.
            "addAccount" to "",
            "removeAccount" to "",
          )
        },
        change = { _, values ->
          buildList {
            values.boolean("signedIn")?.let {
              add(fields("action" to if (it) "signIn" else "signOut"))
            }
            for ((key, action) in
              listOf(
                "email" to "signIn",
                "addAccount" to "addAccount",
                "removeAccount" to "removeAccount",
              )) {
              values
                .string(key)
                ?.trim()
                ?.ifEmpty { null }
                ?.let {
                  add(fields("action" to action, "email" to it))
                }
            }
            values.string("picker")?.let { add(fields("picker" to it)) }
          }
        },
      )

    private val ADS =
      Panel(
        only(
          GmsAdsControlsSpec.SPEC,
          "adOutcome",
          "errorCode",
          CLEAR,
          instead = listOf(ControlSpec.integer("errorCode", "Load error code", 0, 3)),
        ),
        "ads",
        "ads",
        active = { now, _ -> now.boolean("initialized") == true },
        // A code is of a load that fails.
        change = { _, values ->
          listOf(if ("errorCode" in values) fields("adOutcome" to "error") + values else values)
        },
      )

    private val CAST =
      Panel(
        GmsCastControlsSpec.SPEC,
        "cast",
        "cast",
        values = { now ->
          val device = (now["activeDevice"] as? JsonObject)?.string("friendlyName")
          val at = now.number("streamPositionMs") ?: 0.0
          val length = now.number("streamDurationMs") ?: 0.0
          mapOf(
            "session" to
              now.string("castStateName") +
                device?.let { " to $it" }.orEmpty() +
                if (now.boolean("suspended") == true) " (suspended)" else "",
            "player" to
              clip(
                now.string("playerStateName") +
                  (if (at > 0 || length > 0) " " + clock(at) else "") +
                  (if (length > 0) " / " + clock(length) else "") +
                  now.string("mediaTitle")?.let { ": $it" }.orEmpty(),
              ),
          )
        },
      )

    private val HOME =
      Panel(
        GmsHomeControlsSpec.SPEC,
        "gmsHome",
        "matter",
        values = { now ->
          val network =
            now.objects("threadCredentials").firstOrNull { it.boolean("preferred") == true }
          mapOf(
            // `error 13`, as apksim has it.
            "commissionOutcome" to now.string("commissionOutcome")?.substringBefore(' '),
            "devices" to counted(now.objects("devices").map { it.string("deviceName") }, "none"),
            "shares" to "${now.int("shareCount") ?: 0}",
            "thread" to
              (network?.let { "${it.string("networkName")} (${it.string("borderAgentId")})" }
                ?: "none"),
          )
        },
      )

    private val LOCATION =
      Panel(
        GmsLocationControlsSpec.SPEC,
        "gmsLocation",
        "gms-location",
        active = { now, _ ->
          (now.int("listeners") ?: 0) > 0 || now.objects("geofences").isNotEmpty()
        },
        values = { now ->
          mapOf(
            "confidence" to (now.int("activityConfidence") ?: 0),
            "requests" to "${now.int("listeners") ?: 0}",
            "geofenceList" to
              counted(
                now.objects("geofences").map {
                  "${it.string("id")} (${if (it.boolean("inside") == true) "inside" else "outside"})"
                },
                "none",
              ),
          )
        },
        // The activity and its confidence go together.
        change = { now, values ->
          val activity = values.string("activity") ?: now.string("activity") ?: "STILL"
          listOf(
            if ("confidence" in values) values + fields("activity" to activity) else values,
          )
        },
      )

    private val MAPS =
      Panel(
        only(GmsMapsControlsSpec.SPEC, "lat", "lng", "zoom", "overlays"),
        "maps",
        "map",
        active = { _, _ -> true },
        values = { now ->
          val camera = now["camera"] as? JsonObject
          val markers = now.objects("markers").size
          val shapes =
            Regex(" shapes=(\\d+)").find(now.string("status").orEmpty())?.groupValues?.get(1)
          mapOf(
            "lat" to camera?.number("lat"),
            "lng" to camera?.number("lng"),
            "zoom" to camera?.number("zoom"),
            "overlays" to
              "$markers ${if (markers == 1) "marker" else "markers"}, ${shapes ?: 0} other shapes",
          )
        },
        // One half of a place goes with the other.
        change = { now, values ->
          val camera = now["camera"] as? JsonObject
          val place = setOf("lat", "lng")
          val rest =
            if (values.keys.none { it in place }) emptyMap()
            else camera.orEmpty().filterKeys { it in place }
          listOf(rest + values)
        },
      )

    private val NEARBY =
      Panel(
        GmsNearbyControlsSpec.SPEC,
        "nearby",
        "nearby",
        values = { now ->
          fun on(what: String, service: String) =
            if (now.boolean(what) != true) "Off"
            else "On" + now.string(service)?.ifEmpty { null }?.let { ": $it" }.orEmpty()
          fun phones(key: String) =
            counted(now.objects(key).map { it.string("endpointName") }, "None")
          mapOf(
            "advertising" to on("advertising", "advertisingServiceId"),
            "discovering" to on("discovering", "discoveryServiceId"),
            "discovered" to phones("discoveredEndpoints"),
            "pending" to phones("pendingConnections"),
            "connected" to phones("connectedEndpoints"),
          )
        },
        // Each is the first phone's.
        actions =
          listOf("accept" to "pending", "reject" to "pending", "disconnect" to "connected")
            .associate { (action, state) ->
              action to
                { now: JsonObject ->
                  val list = if (state == "pending") "pendingConnections" else "connectedEndpoints"
                  val phone = now.objects(list).firstOrNull()?.string("endpointId")
                  requireNotNull(phone) { "nearby: no phone is $state" }
                  listOf(fields("action" to action, "endpointId" to phone))
                }
            },
      )

    private val PAY =
      Panel(
        GmsPayControlsSpec.SPEC,
        "pay",
        "pay",
        values = { now -> mapOf("passes" to "${now.int("savedPassesCount") ?: 0}") },
      )

    private val SCANNER =
      Panel(
        only(GmsScannerControlsSpec.SPEC, "barcodeValue", "barcodeFormat", "scans"),
        "scanner",
        "scan",
        active = { now, status ->
          (now.int("scanCount") ?: 0) > 0 || " open=true" in status
        },
        values = { now ->
          val next = now.string("status").orEmpty().substringAfter(" next=", "")
          mapOf(
            "barcodeValue" to if (next == "none" || next == "cancel") "" else next,
            "barcodeFormat" to "QR_CODE",
            "scans" to "${now.int("scanCount") ?: 0}",
          )
        },
        kept = setOf("barcodeFormat"),
        // A value and its format are set one after the other, in either order, and go together.
        change = { now, values ->
          val next = now.string("status").orEmpty().substringAfter(" next=", "none")
          val queued = next.takeIf { it != "none" && it != "cancel" }
          val value = (values.string("barcodeValue") ?: queued)?.ifBlank { null }
          if (value == null) emptyList()
          else
            listOf(
              fields("action" to "scanBarcode", "value" to value) +
                (values["barcodeFormat"] ?: now["barcodeFormat"])
                  ?.let { mapOf("format" to it) }
                  .orEmpty(),
            )
        },
      )

    private val BLOCK_STORE =
      Panel(
        only(BlockStoreControlsSpec.SPEC, "entries", CLEAR),
        "blockstore",
        "blockstore",
        values = { now ->
          val status = now.string("status").orEmpty()
          val entries =
            if (status == "empty") 0 else Regex("(?:^| )[^\\s=]+=").findAll(status).count()
          mapOf("entries" to "$entries")
        },
      )

    private val REFERRER =
      Panel(only(InstallReferrerControlsSpec.SPEC, "referrer"), "referrer", "referrer")

    private val RESTORE =
      Panel(
        only(RestoreCredentialControlsSpec.SPEC, "credentials", CLEAR),
        "restoreCredential",
        "google restore-key",
        active = { now, _ -> "credentialId" in now },
        values = { now ->
          mapOf(
            "credentials" to
              (now.string("rpId")?.let { clip("$it (${now.string("userId")})") } ?: "none"),
          )
        },
      )

    private val MODEL =
      Panel(
        GenAiControlsSpec.SPEC,
        GENAI,
        GENAI,
        values = { now ->
          mapOf(
            "pendingCount" to "${now.int("pending") ?: 0}",
            "requestCount" to "${now.int("requests") ?: 0}",
          )
        },
        actions = mapOf(CLEAR to { _: JsonObject -> listOf(fields("op" to CLEAR)) }),
      )

    /** apksim has no word for an update that is not there yet, or that is being installed. */
    private val INSTALLS =
      arrayOf("pending", "downloading", "downloaded", "installed", "failed", "canceled")
    private val FLOWS = mapOf("accept" to "ok", "cancel" to "canceled", "fail" to "error")
    private const val NEWER = 2_100_000

    private val PLAY_CORE =
      Panel(
        only(
          PlayCoreControlsSpec.SPEC,
          *PlayCoreControlsSpec.SPEC.controls.map { it.key() }.toTypedArray(),
          instead =
            listOf(
              ControlSpec.choice("installStatus", "Install status", *INSTALLS).inGroup("Install"),
            ),
        ),
        "playCore",
        "update",
        values = { now ->
          val update = now.string("status").orEmpty()
          val review = now.string("review").orEmpty()
          fun word(name: String, of: String) =
            Regex("(?:^| )$name=(\\S+)").find(of)?.groupValues?.get(1)
          val version = word("available", update)?.toLongOrNull()
          val types = word("types", update)
          val status = word("status", update)
          mapOf(
            "updateAvailable" to (version != null),
            "availableVersionCode" to (version ?: 0),
            "stalenessDays" to 0,
            "priority" to 0,
            "allowFlexible" to (types == null || "flexible" in types),
            "allowImmediate" to (types == null || "immediate" in types),
            "installStatus" to status?.takeIf { it in INSTALLS },
            "updateFlowOutcome" to (FLOWS[word("flow", update)] ?: "ok"),
            "download" to
              (Regex(" status=downloading (\\d+)/(\\d+)").find(update)?.let {
                "${it.groupValues[1]} of ${it.groupValues[2]} bytes"
              } ?: "nothing"),
            "reviewOutcome" to if (word("flow", review) == "quota") "error" else "ok",
            "reviews" to "${now.int("reviewPromptCount") ?: 0}",
          )
        },
        kept = setOf("stalenessDays", "priority"),
        // An update has a version.
        change = { now, values ->
          val none = now.string("status").orEmpty().startsWith("available=none")
          val asked = values.keys.any { it in UPDATE } && values.boolean("updateAvailable") != false
          listOf(
            if (none && asked && "availableVersionCode" !in values)
              fields("availableVersionCode" to NEWER) + values
            else values,
          )
        },
      )
    private val UPDATE =
      setOf("updateAvailable", "stalenessDays", "priority", "allowFlexible", "allowImmediate")

    private val ALL =
      listOf(BILLING, AUTH, ADS, CAST, HOME, LOCATION, MAPS, NEARBY, PAY, SCANNER) +
        listOf(BLOCK_STORE, REFERRER, RESTORE, MODEL, PLAY_CORE)
  }
}
