package ee.schimke.composeai.simulator.service

import java.util.Base64
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull

/**
 * An app's test devices answering: declarative rules that play a fixture's Bluetooth device, so a
 * heart-rate monitor answers a control-point write, headphones answer an AT command over RFCOMM, or
 * a serial device echoes. On the CLI that is a peer, an arbitrary process; here nothing the
 * publisher wrote runs, sim-web only matches the session's events against the rules:
 * ```json
 * [{"on": {"event": "gatt", "op": "write", "address": "C0:FF:EE:00:00:01",
 *          "characteristic": "2A39", "value": "01"},
 *   "send": [{"cmd": "bluetooth", "op": "notify", "address": "C0:FF:EE:00:00:01",
 *             "characteristic": "2A37", "value": "0050"}],
 *   "delayMs": 200}]
 * ```
 * - **`on`** matches the event's fields exactly: `event` (`gatt` or `rfcomm`, required), `op`,
 *   `address`, `characteristic` (a GATT event's UUID), `uuid` (an RFCOMM socket's service), and
 *   `value` or `valuePrefix` as bytes in any form a command takes. **`valueOffset`** compares them
 *   with the event's bytes from that offset on, past a header that changes with each write (a
 *   length or a checksum), so one rule answers a command word whatever surrounds it.
 * - **`device`**, optional, limits a rule to one device's events; its sends go to the device the
 *   event came from.
 * - **`send`** is up to [MAX_SENDS] fixture steps ([SimulatorFixture.COMMANDS] only), each checked
 *   by [SimulatorControlPolicy] at operator level when stored and when a session starts, exactly as
 *   a fixture's are.
 * - **`delayMs`** waits before sending, at most [MAX_DELAY_MS]; **`once`** fires the rule only on
 *   its first match in a session.
 *
 * A session's rules fire at most [MAX_FIRINGS] times per [WINDOW_MILLIS], so two rules can't feed
 * each other for ever; matches over the limit are dropped.
 */
object SimulatorResponders {
  const val MAX_RULES = 32
  const val MAX_SENDS = 8
  const val MAX_DELAY_MS = 10_000L
  const val MAX_BYTES = 32 * 1024
  const val MAX_FIRINGS = 50
  const val WINDOW_MILLIS = 10_000L

  /** The events a rule may answer: a test device's traffic, nothing about the screen. */
  val EVENTS: Set<String> = setOf("gatt", "rfcomm")

  private val ON_KEYS =
    setOf("event", "op", "address", "characteristic", "uuid", "value", "valuePrefix", "valueOffset")
  private val RULE_KEYS = setOf("on", "device", "send", "delayMs", "once")
  private val OP = Regex("[A-Za-z]{1,32}")
  private val ADDRESS = Regex("[0-9A-Fa-f]{2}(:[0-9A-Fa-f]{2}){5}")
  private val UUID =
    Regex(
      "[0-9A-Fa-f]{4}|[0-9A-Fa-f]{8}|" +
        "[0-9A-Fa-f]{8}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{4}-[0-9A-Fa-f]{12}",
    )
  private val HEX = Regex("(?:[0-9a-fA-F]{2}){0,512}")
  private const val BASE_UUID_TAIL = "-0000-1000-8000-00805f9b34fb"

  /** What an event must carry to match; null fields match anything. */
  data class Match(
    val event: String,
    val op: String? = null,
    val address: String? = null,
    val uuid: String? = null,
    val value: String? = null,
    val prefix: Boolean = false,
    /** Where in the event's bytes [value] is compared: a byte offset. */
    val offset: Int = 0,
  ) {
    fun matches(device: SimulatorDevice, rule: Rule, e: JsonObject): Boolean {
      if (rule.device != null && rule.device != device) return false
      if (e.string("event") != event) return false
      if (op != null && e.string("op") != op) return false
      if (address != null && e.string("address")?.uppercase() != address) return false
      if (uuid != null && e.string("uuid")?.let(::fullUuid) != uuid) return false
      if (value != null) {
        val all = e.string("value")?.lowercase() ?: return false
        if (all.length < offset * 2) return false
        val got = all.substring(offset * 2)
        if (if (prefix) !got.startsWith(value) else got != value) return false
      }
      return true
    }
  }

  /** One send, already checked and rebuilt by the policy, for whichever device a rule fires on. */
  data class Send(val byDevice: Map<SimulatorDevice, SimulatorControlPolicy.Decision.Allowed>)

  data class Rule(
    val index: Int,
    val on: Match,
    val device: SimulatorDevice?,
    val sends: List<Send>,
    val delayMs: Long,
    val once: Boolean,
  )

  sealed interface Parsed {
    data class Ok(val rules: List<Rule>) : Parsed

    data class Invalid(val reason: String) : Parsed
  }

  /**
   * [responders]' rules for a session running [devices]; a rule for a device it lacks is skipped.
   */
  fun rules(responders: JsonArray, devices: List<SimulatorDevice>): Parsed {
    if (responders.toString().length > MAX_BYTES) {
      return Parsed.Invalid("responders are larger than ${MAX_BYTES / 1024} KB")
    }
    if (responders.size > MAX_RULES) return Parsed.Invalid("at most $MAX_RULES responders")
    val rules = mutableListOf<Rule>()
    for ((index, element) in responders.withIndex()) {
      val where = "responder $index"
      val rule = element as? JsonObject ?: return Parsed.Invalid("$where is an object")
      (rule.keys - RULE_KEYS).firstOrNull()?.let {
        return Parsed.Invalid("$where: unknown field \"$it\"; a responder has $RULE_KEYS")
      }
      val device =
        when (val d = rule["device"]) {
          null -> null
          else ->
            (d as? JsonPrimitive)?.contentOrNull?.let(SimulatorDevice::of)
              ?: return Parsed.Invalid("$where: \"device\" is phone or watch")
        }
      val on =
        match(rule["on"] as? JsonObject ?: return Parsed.Invalid("$where: \"on\" is an object"))
          .getOrElse {
            return Parsed.Invalid("$where: ${it.message}")
          }
      val delayMs =
        when (val d = rule["delayMs"]) {
          null -> 0L
          else ->
            (d as? JsonPrimitive)?.longOrNull?.takeIf { it in 0..MAX_DELAY_MS }
              ?: return Parsed.Invalid("$where: \"delayMs\" is 0..$MAX_DELAY_MS")
        }
      val once =
        when (val o = rule["once"]) {
          null -> false
          else ->
            (o as? JsonPrimitive)?.booleanOrNull
              ?: return Parsed.Invalid("$where: \"once\" is true or false")
        }
      val sendList =
        rule["send"] as? JsonArray ?: return Parsed.Invalid("$where: \"send\" is a list of steps")
      if (sendList.isEmpty() || sendList.size > MAX_SENDS) {
        return Parsed.Invalid("$where: \"send\" has 1..$MAX_SENDS steps")
      }
      // Fires on the event's own device: checked for every device it could fire on.
      val targets = device?.let { d -> listOf(d).filter { it in devices } } ?: devices
      if (targets.isEmpty()) continue
      val sends = mutableListOf<Send>()
      for (step in sendList) {
        val obj = step as? JsonObject ?: return Parsed.Invalid("$where: a step is an object")
        val cmd =
          (obj["cmd"] as? JsonPrimitive)?.contentOrNull
            ?: return Parsed.Invalid("$where: a step names its \"cmd\"")
        if (cmd !in SimulatorFixture.COMMANDS) {
          return Parsed.Invalid(
            "$where: \"$cmd\" is not a step a responder sends; it sends ${SimulatorFixture.COMMANDS.sorted()}",
          )
        }
        if ("device" in obj) {
          return Parsed.Invalid("$where: a step goes to the event's device, and names none")
        }
        val byDevice = mutableMapOf<SimulatorDevice, SimulatorControlPolicy.Decision.Allowed>()
        for (target in targets) {
          when (
            val decision =
              SimulatorControlPolicy.check(
                JsonObject(obj + ("device" to JsonPrimitive(target.id))),
                devices,
                SimulatorControlPolicy.Tier.OPERATOR,
              )
          ) {
            is SimulatorControlPolicy.Decision.Allowed -> byDevice[target] = decision
            is SimulatorControlPolicy.Decision.Refused ->
              return Parsed.Invalid("$where: ${decision.reason}")
          }
        }
        sends += Send(byDevice)
      }
      rules += Rule(index, on, device, sends, delayMs, once)
    }
    return Parsed.Ok(rules)
  }

  /** Why [responders] cannot be stored, or null: checked as for a paired session. */
  fun problem(responders: JsonArray): String? =
    (rules(responders, SimulatorMode.PAIRED.devices) as? Parsed.Invalid)?.reason

  private fun match(on: JsonObject): Result<Match> = runCatching {
    (on.keys - ON_KEYS).firstOrNull()?.let {
      error("\"on\" has no field \"$it\"; it matches $ON_KEYS")
    }
    fun text(key: String, pattern: Regex): String? =
      on[key]?.let {
        (it as? JsonPrimitive)?.takeIf { p -> p.isString }?.content?.takeIf(pattern::matches)
          ?: error("\"on\".\"$key\" is not valid")
      }
    val event = on["event"]?.let { (it as? JsonPrimitive)?.contentOrNull }
    require(event in EVENTS) { "\"on\".\"event\" is one of ${EVENTS.sorted()}" }
    val characteristic = text("characteristic", UUID)
    val uuid = text("uuid", UUID)
    require(characteristic == null || event == "gatt") { "\"characteristic\" is for gatt events" }
    require(uuid == null || event == "rfcomm") { "\"uuid\" is for rfcomm events (a service)" }
    require(!("value" in on && "valuePrefix" in on)) { "\"on\" has value or valuePrefix, not both" }
    val bytes = on["value"] ?: on["valuePrefix"]
    val offset =
      when (val o = on["valueOffset"]) {
        null -> 0
        else -> {
          require(bytes != null) { "\"valueOffset\" needs value or valuePrefix" }
          (o as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull?.takeIf { it in 0..511 }
            ?: error("\"on\".\"valueOffset\" is 0..511")
        }
      }
    Match(
      event = event!!,
      op = text("op", OP),
      address = text("address", ADDRESS)?.uppercase(),
      uuid = (characteristic ?: uuid)?.let(::fullUuid),
      value =
        bytes?.let { hex(it) ?: error("\"on\" value is bytes: hex, {text}, {base64} or 0..255s") },
      prefix = "valuePrefix" in on,
      offset = offset,
    )
  }

  /** A UUID in its 128-bit lower-case form: `2A37` and `00002a37-…-00805f9b34fb` are one. */
  internal fun fullUuid(uuid: String): String {
    val u = uuid.lowercase()
    return when (u.length) {
      4 -> "0000$u$BASE_UUID_TAIL"
      8 -> "$u$BASE_UUID_TAIL"
      else -> u
    }
  }

  /** [value], as a command takes bytes, in lower-case hex; null when it is not bytes. */
  internal fun hex(value: JsonElement): String? {
    val bytes: ByteArray =
      when (value) {
        is JsonPrimitive ->
          return value.takeIf { it.isString }?.content?.takeIf(HEX::matches)?.lowercase()
        is JsonArray ->
          value
            .map { (it as? JsonPrimitive)?.intOrNull?.takeIf { b -> b in 0..255 } ?: return null }
            .map(Int::toByte)
            .toByteArray()
        is JsonObject -> {
          if (value.size != 1) return null
          val text = (value["text"] as? JsonPrimitive)?.takeIf { it.isString }?.content
          val base64 = (value["base64"] as? JsonPrimitive)?.takeIf { it.isString }?.content
          when {
            text != null -> text.encodeToByteArray()
            base64 != null -> runCatching { Base64.getDecoder().decode(base64) }.getOrNull()
            else -> null
          } ?: return null
        }
      }
    if (bytes.size > 512) return null
    return bytes.joinToString("") { "%02x".format(it) }
  }

  /**
   * A session's rules at run time: [onEvent] says what to send, and when, for one event. It keeps
   * the per-session state, `once` and the rate limit, and sends nothing itself.
   */
  class Engine(private val rules: List<Rule>, private val clock: () -> Long) {
    private val fired = HashSet<Int>()
    private val firings = ArrayDeque<Long>()

    /** What [backend] lacks for the rules: an event that it never sends, or a step. Or null. */
    fun lacks(backend: String): String? = rules.firstNotNullOfOrNull { rule ->
      if (rule.on.event !in SimulatorBackends.events(backend)) "`${rule.on.event}` events"
      else
        rule.sends
          .flatMap { it.byDevice.values }
          .firstNotNullOfOrNull {
            SimulatorBackends.lacks(backend, it.cmd, JsonObject(it.command - "cmd" - "device"))
          }
    }

    data class Firing(
      val rule: Int,
      val delayMs: Long,
      val device: SimulatorDevice,
      val decisions: List<SimulatorControlPolicy.Decision.Allowed>,
    )

    /** What [event] from [device] fires, in rule order; empty past the rate limit. */
    @Synchronized
    fun onEvent(device: SimulatorDevice, event: JsonObject): List<Firing> {
      if (event.string("event") !in EVENTS) return emptyList()
      val out = mutableListOf<Firing>()
      for (rule in rules) {
        if (!rule.on.matches(device, rule, event)) continue
        if (rule.once && rule.index in fired) continue
        val now = clock()
        while (firings.isNotEmpty() && now - firings.first() >= WINDOW_MILLIS) firings.removeFirst()
        if (firings.size >= MAX_FIRINGS) break
        firings.addLast(now)
        fired += rule.index
        val decisions = rule.sends.mapNotNull { it.byDevice[device] }
        if (decisions.isNotEmpty()) out += Firing(rule.index, rule.delayMs, device, decisions)
      }
      return out
    }
  }

  private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull
}
