package ee.schimke.composeai.simulator.service

import java.io.File
import java.util.concurrent.ConcurrentHashMap

/**
 * What a guest gets: a GitHub account sign-in admits only because guests are on, outside the
 * allowlist, organizations and repository that admit members.
 */
data class SimulatorGuestPolicy(
  /** Guests with an open session at once, across the server. */
  val maxUsers: Int = 3,
  /** A guest session's limit, whatever its app allows (an app's own lower limit still holds). */
  val sessionMinutes: Int = 5,
  /** Sessions one guest may start in an hour: a reload or a mode switch counts. */
  val startsPerHour: Int = 12,
  /** How old a GitHub account must be to sign in as a guest; 0 admits a new one. */
  val minAccountAgeDays: Int = 30,
) {
  init {
    require(maxUsers in 1..99) { "the guest user limit is 1..99" }
    require(sessionMinutes in 1..SimulatorAppConfig.MAX_SESSION_MINUTES) {
      "the guest session limit is 1..${SimulatorAppConfig.MAX_SESSION_MINUTES} minutes"
    }
    require(startsPerHour in 1..999) { "guest starts per hour are 1..999" }
    require(minAccountAgeDays in 0..3650) { "the guest account age is 0..3650 days" }
  }
}

/**
 * Guest access, and the operator's switch for it.
 *
 * [policy] null is `SIM_GUESTS=off`: there are no guests at all. Otherwise they are on unless the
 * operator has switched them off at run time (`PUT /admin/simulator/guests`), which [pausedFile]
 * remembers across restarts. Switched off, a guest's cookie no longer signs them in, sign-in admits
 * only members, and their open sessions are ended.
 */
class SimulatorGuests(
  val policy: SimulatorGuestPolicy?,
  private val pausedFile: File? = null,
  private val clock: () -> Long = System::currentTimeMillis,
) {
  @Volatile private var paused: Boolean = pausedFile?.exists() == true

  /** Whether sign-in admits guests, and a guest's cookie still signs them in. */
  val enabled: Boolean
    get() = policy != null && !paused

  /** The operator's switch; false when guests are not configured at all. */
  fun setEnabled(on: Boolean): Boolean {
    if (policy == null) return false
    paused = !on
    pausedFile?.let { f ->
      if (on) f.delete()
      else {
        f.parentFile?.mkdirs()
        f.writeText("guest access switched off by the operator\n")
      }
    }
    return enabled
  }

  private val starts = ConcurrentHashMap<String, ArrayDeque<Long>>()

  /** Whether guest [login] may start another session now; counts it when it may. */
  fun admitStart(login: String): Boolean {
    val limit = policy?.startsPerHour ?: return false
    val now = clock()
    var admitted = false
    starts.compute(login.lowercase()) { _, old ->
      val window = old ?: ArrayDeque()
      while (window.isNotEmpty() && now - window.first() > HOUR_MILLIS) window.removeFirst()
      if (window.size < limit) {
        window.addLast(now)
        admitted = true
      }
      window
    }
    // Bounded by the guests seen within the hour.
    if (starts.size > 1_000) {
      starts.entries.removeIf { (_, w) -> w.lastOrNull()?.let { now - it > HOUR_MILLIS } ?: true }
    }
    return admitted
  }

  /** Gives back the start [admitStart] counted, when the session was refused after all. */
  fun refund(login: String) {
    starts.computeIfPresent(login.lowercase()) { _, window ->
      window.removeLastOrNull()
      window
    }
  }

  private companion object {
    const val HOUR_MILLIS = 60 * 60_000L
  }
}

@kotlinx.serialization.Serializable
data class SimulatorGuestsV1(
  val schema: String = "compose-preview/simulator-guests/v1",
  /** `SIM_GUESTS=on`: guests exist on this server at all. */
  val configured: Boolean,
  /** Configured and not switched off by the operator. */
  val enabled: Boolean,
  val maxUsers: Int? = null,
  val sessionMinutes: Int? = null,
  val startsPerHour: Int? = null,
  val minAccountAgeDays: Int? = null,
  /** Guests with an open session now. */
  val activeUsers: Int = 0,
)

@kotlinx.serialization.Serializable data class SimulatorGuestsRequestV1(val enabled: Boolean)
