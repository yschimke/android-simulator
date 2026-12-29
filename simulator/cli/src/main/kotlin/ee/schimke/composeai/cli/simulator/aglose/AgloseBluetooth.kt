package ee.schimke.composeai.cli.simulator.aglose

import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray

/**
 * The Bluetooth adapter, and the classic devices paired with it (`bluetooth`): headphones and
 * serial ones, which connect, disconnect and have a battery, and whose RFCOMM sockets the test
 * answers. What the app writes to one is an `rfcomm` event, as in the simulator.
 */
internal class AgloseBluetooth(
  private val event: (JsonObject) -> Unit,
  private val app: () -> AgloseApp,
) {
  /** apksim's `rfcommwatch`, from the first device on. */
  private var sockets: AutoCloseable? = null

  /** The devices to connect again when the app does, by address: a device stays connected then. */
  private val connected = LinkedHashMap<String, String>()

  /** The app runs again. */
  @Synchronized
  fun started() {
    close()
    if (connected.isEmpty()) return
    listen()
    connected.values.forEach { act(it) }
  }

  @Synchronized
  fun close() {
    runCatching { sockets?.close() }
    sockets = null
  }

  @Synchronized
  fun handle(request: JsonObject): JsonObject {
    val op = request.string("op") ?: "status"
    require(op in OPS) {
      "bluetooth: the aglose backend's `op` is ${OPS.joinToString()}, not $op"
    }
    if (op == "status") return status()
    val before = devices().filter { it.connected }
    when (op) {
      "enable" -> act("bluetooth on")
      "disable" -> act("bluetooth off")
      "connect" -> connect(request)
      "disconnect" -> act("bluetooth disconnect ${address(request)}")
      "remove" -> act("bluetooth forget ${address(request)}")
      "battery" -> {
        val level = request.whole("level")
        act("bluetooth battery ${address(request)} $level")
        connected.computeIfPresent(address(request)) { _, line ->
          line.replace(BATTERY_WORD, "").replaceFirst(NAME_WORD, " battery=$level$NAME_WORD")
        }
      }
      "rfcomm" -> return socket(act("bluetooth rfcomm send ${to(request)} ${hex(request)}"))
      "rfcommClose" -> return socket(act("bluetooth rfcomm close ${to(request)}"))
    }
    tell(before, devices().filter { it.connected })
    return status()
  }

  private fun connect(request: JsonObject) {
    val address = address(request)
    val profiles = request["profiles"]?.let { request.strings("profiles") }
    val uuids = request.strings("uuids") + request.strings("rfcomm")
    val name = request.string("name")?.replace(LINES, " ")?.trim()
    val known = devices().firstOrNull { it.address == address }?.name
    val line =
      "bluetooth connect $address" +
        (profiles?.let { " profiles=${it.joinToString(",").ifEmpty { "none" }}" } ?: "") +
        (if (uuids.isEmpty()) "" else " uuids=${uuids.joinToString(",")}") +
        (request.int("battery")?.let { " battery=$it" } ?: "") +
        // apksim's own word for one without a name; last, as a name has spaces.
        NAME_WORD +
        (name?.ifEmpty { null } ?: known ?: "Bluetooth device")
    // Before the app hears of the device: it may connect a socket at once.
    if (sockets == null) listen()
    act(line)
    connected[address] = line
  }

  /** A `bluetooth` event for each device that came or went. */
  private fun tell(before: List<Device>, now: List<Device>) {
    val gone = before.filter { old -> now.none { it.address == old.address } }
    gone.forEach { connected.remove(it.address) }
    val came = now.filter { new ->
      before.none { it.address == new.address && it.audio == new.audio }
    }
    for ((devices, state) in listOf(gone to "disconnected", came to "connected")) {
      for (device in devices) {
        event(
          buildJsonObject {
            put("event", "bluetooth")
            put("state", state)
            put("address", device.address)
            put("name", device.name)
            putJsonArray("profiles") { device.audio.forEach { add(it) } }
          },
        )
      }
    }
  }

  private fun status(): JsonObject {
    // "on (STATE_ON, name ..., address ...)", or "none (no android.hardware.bluetooth)"
    val state = act("bluetooth").substringBefore(' ')
    if (state == "none") {
      return buildJsonObject {
        put("present", false)
        put("enabled", false)
      }
    }
    return buildJsonObject {
      put("present", true)
      put("enabled", state == "on")
      put("state", state)
      put("devices", JsonArray(devices().map(::describe)))
      put("rfcomm", JsonArray(SOCKET.findAll(ask("bluetooth rfcomm")).map(::describe).toList()))
    }
  }

  private fun describe(device: Device) = buildJsonObject {
    put("address", device.address)
    put("name", device.name)
    put("bond", "bonded")
    put("connected", device.connected)
    putJsonArray("audio") { device.audio.forEach { add(it) } }
    put("battery", device.battery?.let(::JsonPrimitive) ?: JsonNull)
  }

  private fun describe(socket: MatchResult) = buildJsonObject {
    val (id, address, uuid) = socket.destructured
    put("socket", id.toInt())
    put("address", address)
    put("uuid", uuid)
  }

  private data class Device(
    val address: String,
    val name: String,
    val connected: Boolean,
    val audio: List<String>,
    val battery: Int?,
  )

  private fun devices(): List<Device> =
    ask("bluetooth devices")
      .split(NEXT)
      .drop(1)
      .mapNotNull { DEVICE.matchEntire(it) }
      .map {
        val (address, name, state, profiles, battery) = it.destructured
        Device(
          address,
          name,
          state == "connected",
          profiles.split(' ').filter { p -> p in PROFILES },
          battery.toIntOrNull(),
        )
      }

  private fun listen() {
    sockets = app().rfcomm { line -> event(line)?.let(event) }
  }

  private fun socket(answer: String): JsonObject = buildJsonObject {
    put("socket", answer.filter(Char::isDigit).toInt())
  }

  private fun address(request: JsonObject): String =
    request.required("address").uppercase().also {
      require(ADDRESS.matches(it)) { "bluetooth: not a device's address: $it" }
    }

  private fun to(request: JsonObject) =
    address(request) + (request.int("socket")?.let { "#$it" } ?: "")

  private fun act(line: String): String = app().command(line)

  /** What apksim says to [line]; nothing from an older one, which has the adapter alone. */
  private fun ask(line: String): String =
    try {
      act(line)
    } catch (_: AgloseCommandFailed) {
      ""
    }

  companion object {
    /** The simulator's `op`s that apksim has: all but those of BLE peripherals and its dialog. */
    private val OPS =
      listOf("status", "enable", "disable", "connect", "disconnect", "remove", "battery") +
        listOf("rfcomm", "rfcommClose")

    val FIELDS: Map<String, Set<String>> =
      mapOf(
        "bluetooth" to
          setOf("op", "address", "name", "profiles", "uuids", "rfcomm", "battery", "level") +
            setOf("socket", "value"),
      )

    private const val NAME_WORD = " name="
    private val BATTERY_WORD = Regex(" battery=\\d+(?= name=)")
    private val PROFILES = listOf("a2dp", "hfp")
    private val LINES = Regex("\\s+")
    private val ADDRESS = Regex("[0-9A-F]{2}(:[0-9A-F]{2}){5}")
    private val NEXT = Regex("""; (?=[0-9A-F]{2}(?::[0-9A-F]{2}){5} ")""")
    private val DEVICE =
      Regex(
        """(\S+) "(.*)" (connected|disconnected)(?: \(([^)]*)\))?(?:, battery (\d+))?""",
      )
    private val SOCKET = Regex("""(\d+) ((?:[0-9A-F]{2}:){5}[0-9A-F]{2}) ([0-9a-f-]{36})""")
    private val EVENT =
      Regex("""rfcomm (open|write|close|refused)(?: (\d+))? ((?:\w\w:){5}\w\w) (\S+)(?: (\w+))?""")

    /** The `rfcomm` event of an `rfcommwatch` [line], or null for another. */
    fun event(line: String): JsonObject? =
      EVENT.matchEntire(line)?.let {
        val (op, socket, address, uuid, value) = it.destructured
        buildJsonObject {
          put("event", "rfcomm")
          put("op", op)
          put("address", address)
          put("uuid", uuid)
          if (socket.isNotEmpty()) put("socket", socket.toInt())
          if (value.isNotEmpty()) put("value", value)
        }
      }

    /**
     * The `value` of [request], as the simulator takes one: hex, `{text}`, `{base64}` or a list.
     */
    fun hex(request: JsonObject): String =
      when (val value = request["value"]) {
        is JsonObject ->
          value.string("text")?.encodeToByteArray()?.let(::hex)
            ?: value.string("base64")?.let { hex(Base64.getDecoder().decode(it)) }
            ?: value.string("hex")?.let(::hex)
        is JsonArray -> hex(value.map { (it as JsonPrimitive).int.toByte() }.toByteArray())
        is JsonPrimitive -> hex(value.content)
        else -> null
      } ?: throw IllegalArgumentException("`value` is hex, {text}, {base64} or a list of bytes")

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }

    private fun hex(text: String) =
      text.replace(Regex("[\\s:_-]"), "").removePrefix("0x").removePrefix("0X").also {
        require(
          it.length % 2 == 0 && it.all { c -> c.isDigit() || c.lowercaseChar() in 'a'..'f' },
        ) {
          "`value` is not hex: $text"
        }
      }
  }
}
