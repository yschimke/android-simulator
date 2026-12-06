package ee.schimke.composeai.simulator.service

import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.ConcurrentHashMap

/**
 * A device's state as it moves to another machine: the top activity and its saved state
 * (`savedState`), the display settings, and the app's data
 * ([ee.schimke.composeai.simulator.launch.AppDataArchive] zip). Any part may be missing; what is
 * there is restored.
 */
class HandedOver(
  val activity: String? = null,
  val savedState: String? = null,
  val night: Boolean? = null,
  val fontScale: Double? = null,
  val data: ByteArray? = null,
)

/**
 * Sessions moving between the web viewer and the desktop window, by one-time code. A code is the
 * whole credential: it is long, random, used once, and lives [ttlMillis]. The browser or desktop
 * that makes one opens the other with it (`android-simulator://handoff?server=…&code=…`, or
 * `/simulator/<app>?handoff=…`), which redeems it.
 *
 * - [Handoff.Stream]: the same running session, watched and driven from the other side; redeeming
 *   gives its secret.
 * - [Handoff.Resume]: the session's state, to start the app from on the other side (the desktop
 *   runs it locally; the server starts a new session with it).
 */
class SimulatorHandoffs(
  private val clock: () -> Long = System::currentTimeMillis,
  val ttlMillis: Long = 5 * 60_000L,
  private val maxHeld: Int = 200,
) {
  sealed interface Handoff {
    val appId: String
    val createdAtMillis: Long

    class Stream(
      override val appId: String,
      override val createdAtMillis: Long,
      val sessionId: String,
      val secret: String,
    ) : Handoff

    class Resume(
      override val appId: String,
      override val createdAtMillis: Long,
      val mode: String,
      val version: String?,
      val devices: Map<SimulatorDevice, HandedOver>,
    ) : Handoff {
      val bytes: Long
        get() =
          devices.values.sumOf { (it.data?.size ?: 0).toLong() + (it.savedState?.length ?: 0) }
    }
  }

  private val held = ConcurrentHashMap<String, Handoff>()

  /** Holds [handoff] and returns its code. */
  fun put(handoff: Handoff): String {
    sweep()
    // Full: the oldest goes. Codes are short-lived; a server never needs many at once.
    while (held.size >= maxHeld) {
      held.entries.minByOrNull { it.value.createdAtMillis }?.let { held.remove(it.key) } ?: break
    }
    val code =
      Base64.getUrlEncoder().withoutPadding().encodeToString(ByteArray(24).also(RANDOM::nextBytes))
    held[code] = handoff
    return code
  }

  /** The handoff [code] names, once: null for one unknown, used or expired. */
  fun take(code: String): Handoff? {
    val handoff = held.remove(code) ?: return null
    return handoff.takeIf { clock() - it.createdAtMillis <= ttlMillis }
  }

  /** The handoff [code] names, left held: for checking a request before it spends the code. */
  fun peek(code: String): Handoff? =
    held[code]?.takeIf { clock() - it.createdAtMillis <= ttlMillis }

  /**
   * [handoff], taken with [code], held again: the start it was for did not happen (busy,
   * unavailable), so the person can retry within its original lifetime.
   */
  fun giveBack(code: String, handoff: Handoff) {
    if (clock() - handoff.createdAtMillis <= ttlMillis) held.putIfAbsent(code, handoff)
  }

  fun expiresAt(handoff: Handoff): Long = handoff.createdAtMillis + ttlMillis

  private fun sweep() {
    val now = clock()
    held.entries.removeIf { now - it.value.createdAtMillis > ttlMillis }
  }

  private companion object {
    val RANDOM = SecureRandom()
  }
}
