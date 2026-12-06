package ee.schimke.composeai.cli.simulator.device

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Simulated GSM voice call state shared between gRPC (`sendPhone`, `setPhoneNumber`) and the
 * emulator console (`gsm call`, `gsm accept`, `gsm hold`, `gsm cancel`, `gsm list`). State changes
 * broadcast `android.intent.action.PHONE_STATE` into the running simulator.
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

  private val calls = LinkedHashMap<String, State>()

  fun setPhoneNumber(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    phoneNumber = number
    return Outcome.OK
  }

  fun initCall(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    synchronized(this) {
      if (number in calls) return Outcome.INVALID_ACTION
      calls[number] = State.INCOMING
    }
    broadcastPhoneState("RINGING", number)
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
    broadcastPhoneState("OFFHOOK", number)
    return Outcome.OK
  }

  fun hold(raw: String): Outcome {
    val number = normalize(raw) ?: return Outcome.BAD_NUMBER
    synchronized(this) {
      if (calls[number] != State.ACTIVE) return Outcome.INVALID_ACTION
      calls[number] = State.HELD
    }
    broadcastPhoneState("OFFHOOK", number)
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
    broadcastPhoneState("OFFHOOK", number)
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
    broadcastPhoneState(nextState.first, nextState.second)
    return Outcome.OK
  }

  @Synchronized fun list(): List<Call> = calls.entries.map { Call(it.key, it.value) }

  private fun broadcastPhoneState(state: String, number: String?) {
    val extras = buildMap {
      put("state", JsonPrimitive(state))
      if (number != null) put("incoming_number", JsonPrimitive(number))
    }
    runCatching {
      device
        .simulator()
        .request(
          "broadcast",
          "action" to JsonPrimitive("android.intent.action.PHONE_STATE"),
          "extras" to JsonObject(extras),
        )
    }
      .onFailure { device.log("phone state broadcast failed: ${it.message}") }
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
