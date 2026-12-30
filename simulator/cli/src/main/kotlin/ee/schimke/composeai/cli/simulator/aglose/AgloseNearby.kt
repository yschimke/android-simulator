package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.aglose.AgloseGoogle.Companion.play
import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Nearby Connections (`nearby`): the made-up phones around this one, what they answer and send. An
 * endpoint is one of apksim's phones, which has the endpoint's id there. apksim calls no phone by
 * the name of another, and makes the digits both sides see itself.
 */
internal class AgloseNearby(private val app: () -> AgloseApp) {
  /** The simulator's endpoints accept when the command says so. */
  fun started() {
    act("nearby answer ask")
  }

  fun handle(request: JsonObject): JsonObject {
    val id = request.string("endpointId")
    fun endpoint() = word("endpointId", requireNotNull(id) { "nearby: `endpointId` is required" })
    when (val action = request.string("action")?.lowercase().orEmpty()) {
      "",
      "state" -> {}
      "clear" -> {
        phones(act("nearby")).forEach { act("nearby remove ${it.id}") }
        listOf("nearby transfer ok", "nearby fail ok").forEach(::act)
        started()
      }
      "discoverendpoint",
      "discover",
      "endpointfound" -> near(endpoint(), request, request.string("serviceId"))
      "loseendpoint",
      "endpointlost" -> act("nearby remove ${endpoint()}")
      "incomingconnection",
      "connectrequest" -> {
        near(endpoint(), request, null)
        act("nearby connect $id")
        if (request.boolean("autoAccept") == true) act("nearby accept $id")
      }
      "accept",
      "acceptconnection" -> act("nearby accept ${endpoint()}")
      "reject",
      "rejectconnection" -> act("nearby reject ${endpoint()}")
      "disconnect",
      "disconnectendpoint" -> act("nearby disconnect ${endpoint()}")
      "receivepayload",
      "payload" -> act("nearby send-bytes ${endpoint()} ${payload(request)}")
      else -> throw IllegalArgumentException("nearby: the aglose backend's `action` has no $action")
    }
    return state()
  }

  /** The phone [id] is around, by the name the request has for it. */
  private fun near(id: String, request: JsonObject, service: String?) {
    val there = phones(act("nearby")).firstOrNull { it.id == id }
    val name = request.string("endpointName") ?: there?.name ?: id
    require(name.isNotBlank() && name.none { it == '\n' || it == '\r' || it == '"' }) {
      "nearby: `endpointName` is one line of text without quotes"
    }
    if (there?.name == name && service == null) return
    if (there != null) act("nearby remove $id")
    val of = service?.takeIf(String::isNotEmpty)?.let { " service=" + word("serviceId", it) }
    act("nearby add id=$id${of.orEmpty()} $name")
  }

  /** Base64, which has no spaces for apksim's command line to split. */
  private fun payload(request: JsonObject): String {
    val bytes =
      request.string("base64")?.let { Base64.getDecoder().decode(it) }
        ?: TEXTS.firstNotNullOfOrNull(request::string)?.encodeToByteArray()
    require(bytes != null && bytes.isNotEmpty()) {
      "nearby: `base64` or `text` is required, and not empty"
    }
    return Base64.getEncoder().encodeToString(bytes)
  }

  private fun state(): JsonObject {
    val status = act("nearby")
    val phones = phones(status)
    val advertised = ADVERTISED.find(status)?.destructured
    val discovered = Regex(" discovering=(\\S+) phones=").find(status)?.groupValues?.get(1)
    return buildJsonObject {
      put("advertising", advertised != null)
      put("advertisingServiceId", advertised?.component1().orEmpty())
      put("advertisingEndpointName", advertised?.component2().orEmpty())
      put("discovering", discovered != null && discovered != "none")
      put("discoveryServiceId", discovered?.takeIf { it != "none" }.orEmpty())
      endpoints("discoveredEndpoints", phones.filter { it.state in setOf("near", "found") })
      endpoints("pendingConnections", phones.filter { it.state in PENDING }) {
        put("localAccepted", it.state == "to accept")
      }
      endpoints("connectedEndpoints", phones.filter { it.state == "connected" })
      put("status", status)
    }
  }

  private fun JsonObjectBuilder.endpoints(
    field: String,
    phones: List<Phone>,
    more: JsonObjectBuilder.(Phone) -> Unit = {},
  ) {
    val each = phones.map {
      buildJsonObject {
        put("endpointId", it.id)
        put("endpointName", it.name)
        more(it)
      }
    }
    put(field, JsonArray(each))
  }

  private class Phone(val id: String, val name: String, val state: String)

  /** One after the other from the list's start: a name may have what ends the list. */
  private fun phones(status: String): List<Phone> = buildList {
    var at = status.indexOf(PHONES) + PHONES.length
    while (true) {
      val phone = PHONE.matchAt(status, at) ?: break
      add(Phone(phone.groupValues[1], phone.groupValues[2], phone.groupValues[3]))
      at = phone.range.last + 1
      if (status.startsWith(", ", at)) at += 2 else break
    }
  }

  private fun word(field: String, value: String): String {
    require(value.isNotEmpty() && value.none(Char::isWhitespace)) {
      "nearby: the aglose backend takes no spaces in `$field`"
    }
    return value
  }

  private fun act(line: String): String = app().play(line)

  companion object {
    private val TEXTS = listOf("utf8", "text", "data")
    val FIELDS =
      TEXTS.toSet() +
        setOf("action", "endpointId", "endpointName", "serviceId", "autoAccept", "base64")

    /** apksim's words for a connection asked for: before the app has accepted it, and after. */
    private val PENDING = setOf("asked", "to accept")
    private val ADVERTISED = Regex("""^advertising=(\S+) as="(.*)" discovering=""")
    private const val PHONES = " phones=["
    private val PHONE = Regex("""(\S+) "([^"]*)" (near|found|asked|to accept|connected)""")
  }
}
