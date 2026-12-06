package ee.schimke.composeai.cli.simulator.device

import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonPrimitive

/**
 * Simulated GSM voice call state shared between gRPC (`sendPhone`, `setPhoneNumber`) and the
 * emulator console (`gsm call`, `gsm accept`, `gsm hold`, `gsm cancel`, `gsm list`). State changes
 * update `TelephonyManager` (call state, listeners, and line 1 number) and broadcast
 * `android.intent.action.PHONE_STATE` inside the running simulator.
 */
internal class PhoneCalls(private val device: VirtualDevice) {

  enum class State(val consoleLabel: String) {
    INCOMING("incoming"),
    ACTIVE("active"),
    HELD("held"),
  }

  data class Call(val number: String, val state: State)

  enum class Outcome {
    OK,
    BAD_NUMBER,
    INVALID_ACTION,
  }

  @Volatile
  var phoneNumber: String = "1555521${device.config.consolePort}"
    private set

  @Volatile
  var hasConfiguredPhoneNumber: Boolean = false
    private set

  private val calls = LinkedHashMap<String, State>()

  fun setPhoneNumber(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    phoneNumber = number
    hasConfiguredPhoneNumber = true
    runCatching {
      device.simulator().request("telephony", "phoneNumber" to JsonPrimitive(number))
    }
      .onFailure { device.log("telephony phoneNumber update failed: ${it.message}") }
    return Outcome.OK
  }

  /** Reapplies the configured phone number to a freshly booted replacement simulator JVM. */
  fun syncTo(simulator: SimulatorLink) {
    if (!hasConfiguredPhoneNumber) return
    val number = phoneNumber
    runCatching { simulator.request("telephony", "phoneNumber" to JsonPrimitive(number)) }
      .onFailure { device.log("telephony phoneNumber sync failed: ${it.message}") }
  }

  fun initCall(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    synchronized(this) {
      if (number in calls) return Outcome.INVALID_ACTION
      calls[number] = State.INCOMING
    }
    updateTelephonyState("RINGING", number)
    return Outcome.OK
  }

  fun accept(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    synchronized(this) {
      val current = calls[number] ?: return Outcome.INVALID_ACTION
      if (current != State.INCOMING && current != State.HELD) return Outcome.INVALID_ACTION
      for ((other, state) in calls.entries) {
        if (other != number && state == State.ACTIVE) calls[other] = State.HELD
      }
      calls[number] = State.ACTIVE
    }
    updateTelephonyState("OFFHOOK", number)
    return Outcome.OK
  }

  fun hold(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    synchronized(this) {
      if (calls[number] != State.ACTIVE) return Outcome.INVALID_ACTION
      calls[number] = State.HELD
    }
    updateTelephonyState("OFFHOOK", number)
    return Outcome.OK
  }

  fun resume(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    synchronized(this) {
      if (calls[number] != State.HELD) return Outcome.INVALID_ACTION
      for ((other, state) in calls.entries) {
        if (other != number && state == State.ACTIVE) calls[other] = State.HELD
      }
      calls[number] = State.ACTIVE
    }
    updateTelephonyState("OFFHOOK", number)
    return Outcome.OK
  }

  fun cancel(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    val nextState: Pair<String, String?> =
      synchronized(this) {
        if (calls.remove(number) == null) return Outcome.INVALID_ACTION
        val incoming = calls.entries.firstOrNull { it.value == State.INCOMING }?.key
        val activeOrHeld = calls.entries.firstOrNull()?.key
        when {
          incoming != null -> "RINGING" to incoming
          activeOrHeld != null -> "OFFHOOK" to activeOrHeld
          else -> "IDLE" to null
        }
      }
    updateTelephonyState(nextState.first, nextState.second)
    return Outcome.OK
  }

  @Synchronized fun list(): List<Call> = calls.entries.map { Call(it.key, it.value) }

  private fun updateTelephonyState(state: String, number: String?) {
    val fields = mutableListOf<Pair<String, JsonElement>>("callState" to JsonPrimitive(state))
    if (number != null) fields += "incomingNumber" to JsonPrimitive(number)
    runCatching { device.simulator().request("telephony", *fields.toTypedArray()) }
      .onFailure { device.log("telephony state update failed: ${it.message}") }
  }

  companion object {
    private val VALID_CHARS = Regex("""[0-9+*#() \-]+""")

    internal fun normalize(raw: String): String? {
      val trimmed = raw.trim()
      if (trimmed.isEmpty() || !VALID_CHARS.matches(trimmed)) return null
      if (trimmed.none { it.isDigit() }) return null
      return trimmed
    }
  }
}
