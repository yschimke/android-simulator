package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.aglose.AgloseGoogle.Companion.play
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put

/**
 * Google Home (`gmsHome`): the Matter devices in the home, how the next one is added, and the
 * credentials of Thread networks. apksim knows a device by its name: the id a request gives one is
 * kept here, and a device the app added has its name for one.
 */
internal class AgloseHome(private val app: () -> AgloseApp) {
  /** The ids that requests gave, by the device's name. */
  private val ids = mutableMapOf<String, String>()

  /** What apksim asks the user goes through at once, as the simulator has it. */
  fun started() {
    ids.clear()
    screens("ok")
  }

  fun handle(request: JsonObject): JsonObject {
    when (val action = request.string("action")?.lowercase().orEmpty()) {
      "",
      "state",
      "commissionoutcome" -> {}
      "clear" -> {
        listOf("matter clear", "thread clear").forEach(::act)
        started()
      }
      "adddevice" -> add(request)
      "removedevice" -> {
        val id = requireNotNull(request.string("deviceId")) { "gmsHome: `deviceId` is required" }
        val name = ids.entries.firstOrNull { it.value == id }?.key ?: id
        act("matter remove ${line("deviceId", name)}")
        ids -= name
      }
      "setthreadcredentials" -> thread(request)
      "clearthreadcredentials" -> {
        val screen = SCREEN.find(act("thread"))?.groupValues?.get(1)
        act("thread clear")
        screen?.let { act("thread screen $it") }
      }
      else ->
        throw IllegalArgumentException("gmsHome: the aglose backend's `action` has no $action")
    }
    val outcome = OUTCOMES.firstNotNullOfOrNull(request::string)
    if (outcome != null) {
      screens(
        requireNotNull(SCREENS[outcome.trim().lowercase()]) {
          "gmsHome: `commissionOutcome` is ok, canceled or error"
        },
      )
    } else {
      require(!request.string("action").equals("commissionOutcome", ignoreCase = true)) {
        "gmsHome: `outcome` is required"
      }
    }
    return state()
  }

  /** The Thread screen has no error to give. */
  private fun screens(how: String) {
    act("matter screen $how")
    act("thread screen ${if (how == "cancel") how else "ok"}")
  }

  private fun add(request: JsonObject) {
    val name = line("deviceName", request.string("deviceName") ?: "Matter Device")
    val room = request.string("roomName")?.takeIf(String::isNotBlank)?.let { line("roomName", it) }
    val options = buildList {
      add("vendor=" + (request.number("vendorId")?.toInt() ?: TEST_VENDOR))
      add("product=" + (request.number("productId")?.toInt() ?: TEST_PRODUCT))
      room?.let { add("room=" + it.replace(' ', '_')) }
    }
    val id = request.string("deviceId")?.takeIf(String::isNotBlank)
    // An id is one device's: what had it, or this name, makes way.
    val before = devices(act("matter")).map(Device::name)
    before
      .filter { it == name || id != null && (ids[it] ?: it) == id }
      .forEach {
        act("matter remove $it")
        ids -= it
      }
    act("matter add ${options.joinToString(" ")} $name")
    ids -= name
    id?.let { ids[name] = it }
  }

  /** As if the app had added them: it may then read them all without asking. */
  private fun thread(request: JsonObject) {
    val id = (request.string("borderAgentId") ?: ROUTER).lowercase()
    require(HEX.matches(id)) { "gmsHome: `borderAgentId` is hex" }
    val dataset = request.string("datasetHex") ?: request.string("dataset")
    if (dataset != null) {
      require(HEX.matches(dataset)) { "gmsHome: the aglose backend takes a dataset in hex" }
      act("thread add id=$id own $dataset")
    } else {
      val name =
        requireNotNull(request.string("networkName")) {
          "gmsHome: `datasetHex` is required, or a `networkName` to make one up for"
        }
      act("thread new id=$id own ${line("networkName", name)}")
    }
    if (request.boolean("preferred") != false) act("thread prefer $id")
  }

  private fun state(): JsonObject {
    val matter = act("matter")
    val thread = act("thread")
    val devices = devices(matter)
    val screen = SCREEN.find(matter)?.groupValues?.get(1)
    val shared = matter.substringAfterLast(" shared=[", "").substringBefore(']')
    val preferred = Regex(" preferred=(\\S+) credentials=").find(thread)?.groupValues?.get(1)
    val credentials = CREDENTIALS.findAll(thread.substringAfter(" credentials=[", "")).toList()
    return buildJsonObject {
      put("commissionOutcome", if (screen == "cancel") "canceled" else screen.orEmpty())
      put("devices", JsonArray(devices.map(::describe)))
      put("deviceCount", devices.size)
      put("shareCount", if (shared.isEmpty()) 0 else shared.split(", ").size)
      put(
        "threadCredentials",
        JsonArray(
          credentials.map {
            val (id, name, dataset) = it.destructured
            buildJsonObject {
              put("borderAgentId", id)
              put("datasetHex", dataset)
              put("networkName", name)
              put("preferred", id == preferred)
            }
          },
        ),
      )
      put("hasPreferredThreadCredentials", preferred != null && preferred != "none")
      credentials
        .firstOrNull { it.groupValues[1] == preferred }
        ?.let { put("preferredThreadDatasetHex", it.groupValues[3]) }
      put("status", "$matter\n$thread")
    }
  }

  private fun describe(device: Device) = buildJsonObject {
    put("deviceId", ids[device.name] ?: device.name)
    put("deviceName", device.name)
    put("vendorId", device.vendor)
    put("productId", device.product)
    put("roomName", device.room)
    put("token", device.token)
  }

  private class Device(
    val name: String,
    val vendor: Int,
    val product: Int,
    val room: String,
    val token: String,
  )

  private fun devices(status: String): List<Device> =
    DEVICE.findAll(status.substringAfter(" devices=[", ""))
      .map {
        val (name, vendor, product, room, token) = it.destructured
        Device(name, vendor.toInt(16), product.toInt(16), room, token)
      }
      .toList()

  private fun line(field: String, value: String): String {
    require(value.isNotBlank() && value.none { it == '\n' || it == '\r' || it == '"' }) {
      "gmsHome: `$field` is one line of text without quotes"
    }
    return value
  }

  private fun act(line: String): String = app().play(line)

  companion object {
    private val OUTCOMES = listOf("commissionOutcome", "outcome", "value")
    val FIELDS =
      OUTCOMES.toSet() +
        setOf("action", "deviceId", "deviceName", "vendorId", "productId", "roomName") +
        setOf("dataset", "datasetHex", "borderAgentId", "networkName", "preferred")

    /** The simulator's outcomes, and apksim's; the error is its ERROR (13). */
    private val SCREENS =
      mapOf(
        "ok" to "ok",
        "success" to "ok",
        "canceled" to "cancel",
        "cancelled" to "cancel",
        "error" to "error 13",
      )
    private const val TEST_VENDOR = 0xFFF1
    private const val TEST_PRODUCT = 0x8000
    private const val ROUTER = "0000000000000001"
    private val HEX = Regex("([0-9a-fA-F]{2})+")
    private val SCREEN = Regex("^screen=(\\w+)")
    private val DEVICE =
      Regex(
        """"([^"]*)" vendor=0x(\w+) product=0x(\w+) type=0x\w+(?: room="([^"]*)")?(?: token="([^"]*)")?""",
      )
    private val CREDENTIALS = Regex("""([0-9a-f]+) "([^"]*)"(?: own)? ([0-9a-f]+)[,\]]""")
  }
}
