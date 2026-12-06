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
  private val dispatchLock = Any()

  fun setPhoneNumber(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    phoneNumber = number
    hasConfiguredPhoneNumber = true
    val sim = runCatching { device.simulator() }.getOrNull()
    if (sim != null) {
      synchronized(dispatchLock) {
        runCatching { sim.request("telephony", "phoneNumber" to JsonPrimitive(phoneNumber)) }
          .onFailure { device.log("telephony phoneNumber update failed: ${it.message}") }
      }
    }
    return Outcome.OK
  }

  /** Whether any telephony state needs to be reapplied when a replacement simulator JVM boots. */
  fun hasStateToSync(): Boolean =
    hasConfiguredPhoneNumber || synchronized(this) { calls.isNotEmpty() }

  /**
   * Reapplies configured telephony state (phone number and any tracked active/ringing calls) to a
   * freshly booted replacement simulator JVM so `TelephonyManager` stays in sync with [calls].
   */
  fun syncTo(simulator: SimulatorLink) {
    synchronized(dispatchLock) {
      val fields = mutableListOf<Pair<String, JsonElement>>()
      if (hasConfiguredPhoneNumber) {
        fields += "phoneNumber" to JsonPrimitive(phoneNumber)
      }
      val callState = synchronized(this) { aggregateCallStateLocked() }
      if (callState != null) {
        fields += "callState" to JsonPrimitive(callState.first)
        callState.second?.let { fields += "incomingNumber" to JsonPrimitive(it) }
      }
      if (fields.isEmpty()) return
      runCatching { simulator.request("telephony", *fields.toTypedArray()) }
        .onFailure { device.log("telephony state sync failed: ${it.message}") }
    }
  }

  fun initCall(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    val nextState =
      synchronized(this) {
        if (number in calls) return Outcome.INVALID_ACTION
        calls[number] = State.INCOMING
        aggregateCallStateLocked() ?: ("IDLE" to null)
      }
    updateTelephonyState(nextState.first, nextState.second)
    return Outcome.OK
  }

  fun accept(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    val nextState =
      synchronized(this) {
        val current = calls[number] ?: return Outcome.INVALID_ACTION
        if (current != State.INCOMING && current != State.HELD) return Outcome.INVALID_ACTION
        for ((other, state) in calls.entries) {
          if (other != number && state == State.ACTIVE) calls[other] = State.HELD
        }
        calls[number] = State.ACTIVE
        aggregateCallStateLocked() ?: ("IDLE" to null)
      }
    updateTelephonyState(nextState.first, nextState.second)
    return Outcome.OK
  }

  fun hold(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    val nextState =
      synchronized(this) {
        if (calls[number] != State.ACTIVE) return Outcome.INVALID_ACTION
        calls[number] = State.HELD
        aggregateCallStateLocked() ?: ("IDLE" to null)
      }
    updateTelephonyState(nextState.first, nextState.second)
    return Outcome.OK
  }

  fun resume(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    val nextState =
      synchronized(this) {
        if (calls[number] != State.HELD) return Outcome.INVALID_ACTION
        for ((other, state) in calls.entries) {
          if (other != number && state == State.ACTIVE) calls[other] = State.HELD
        }
        calls[number] = State.ACTIVE
        aggregateCallStateLocked() ?: ("IDLE" to null)
      }
    updateTelephonyState(nextState.first, nextState.second)
    return Outcome.OK
  }

  fun cancel(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    val nextState: Pair<String, String?> =
      synchronized(this) {
        if (calls.remove(number) == null) return Outcome.INVALID_ACTION
        aggregateCallStateLocked() ?: ("IDLE" to null)
      }
    updateTelephonyState(nextState.first, nextState.second)
    return Outcome.OK
  }

  @Synchronized fun list(): List<Call> = calls.entries.map { Call(it.key, it.value) }

  private fun aggregateCallStateLocked(): Pair<String, String?>? {
    if (calls.isEmpty()) return null
    val incoming = calls.entries.firstOrNull { it.value == State.INCOMING }?.key
    if (incoming != null) return "RINGING" to incoming
    val active = calls.entries.firstOrNull { it.value == State.ACTIVE }?.key
    if (active != null) return "OFFHOOK" to active
    val held = calls.entries.firstOrNull()?.key
    return if (held != null) "OFFHOOK" to held else null
  }

  private fun updateTelephonyState(state: String, number: String?) {
    val fields = mutableListOf<Pair<String, JsonElement>>("callState" to JsonPrimitive(state))
    if (number != null) fields += "incomingNumber" to JsonPrimitive(number)
    val sim =
      runCatching { device.simulator() }
        .onFailure { device.log("telephony state update failed: ${it.message}") }
        .getOrNull() ?: return
    synchronized(dispatchLock) {
      runCatching { sim.request("telephony", *fields.toTypedArray()) }
        .onFailure { device.log("telephony state update failed: ${it.message}") }
    }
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
