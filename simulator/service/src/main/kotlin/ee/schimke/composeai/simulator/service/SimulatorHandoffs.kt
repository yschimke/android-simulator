package ee.schimke.composeai.simulator.service

import java.security.SecureRandom
import java.util.Base64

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
  private val maxTotalBytes: Long = DEFAULT_MAX_TOTAL_BYTES,
  private val maxPerActor: Int = DEFAULT_MAX_PER_ACTOR,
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

  private class Entry(val handoff: Handoff, val actor: String?)

  private val lock = Any()
  private val held = LinkedHashMap<String, Entry>()
  private val takenActors = LinkedHashMap<String, Pair<String, Long>>()

  private fun Handoff.byteSize(): Long = (this as? Handoff.Resume)?.bytes ?: 0L

  private fun totalBytes(): Long = held.values.sumOf { it.handoff.byteSize() }

  /**
   * Holds [handoff] for [actor] and returns its code, or null if the global byte ceiling or
   * capacity would be exceeded without evicting another actor's handoffs.
   */
  fun put(handoff: Handoff, actor: String? = null): String? =
    synchronized(lock) {
      sweepLocked()
      val needed = handoff.byteSize()
      if (needed > maxTotalBytes) return null
      if (actor != null) {
        while (held.values.count { it.actor == actor } >= maxPerActor) {
          val oldest =
            held.entries
              .filter { it.value.actor == actor }
              .minByOrNull { it.value.handoff.createdAtMillis } ?: break
          held.remove(oldest.key)
        }
      }
      while (held.size >= maxHeld || totalBytes() + needed > maxTotalBytes) {
        val candidate =
          if (actor != null) {
            held.entries
              .filter { it.value.actor == actor }
              .minByOrNull { it.value.handoff.createdAtMillis }
          } else {
            held.entries.minByOrNull { it.value.handoff.createdAtMillis }
          } ?: return null
        held.remove(candidate.key)
      }
      val code =
        Base64.getUrlEncoder()
          .withoutPadding()
          .encodeToString(ByteArray(24).also(RANDOM::nextBytes))
      held[code] = Entry(handoff, actor)
      code
    }

  /** The handoff [code] names, once: null for one unknown, used or expired. */
  fun take(code: String): Handoff? =
    synchronized(lock) {
      val entry = held.remove(code) ?: return null
      if (clock() - entry.handoff.createdAtMillis > ttlMillis) return null
      if (entry.actor != null) {
        takenActors[code] = entry.actor to entry.handoff.createdAtMillis
      }
      entry.handoff
    }

  /** The handoff [code] names, left held: for checking a request before it spends the code. */
  fun peek(code: String): Handoff? =
    synchronized(lock) { held[code]?.handoff?.takeIf { clock() - it.createdAtMillis <= ttlMillis } }

  /**
   * [handoff], taken with [code], held again: the start it was for did not happen (busy,
   * unavailable), so the person can retry within its original lifetime.
   */
  fun giveBack(code: String, handoff: Handoff, actor: String? = null) {
    synchronized(lock) {
      sweepLocked()
      val owner = actor ?: takenActors.remove(code)?.first
      if (clock() - handoff.createdAtMillis > ttlMillis) return
      if (held.containsKey(code)) return
      if (owner != null && held.values.count { it.actor == owner } >= maxPerActor) return
      if (held.size >= maxHeld || totalBytes() + handoff.byteSize() > maxTotalBytes) return
      held[code] = Entry(handoff, owner)
    }
  }

  fun expiresAt(handoff: Handoff): Long = handoff.createdAtMillis + ttlMillis

  private fun sweepLocked() {
    val now = clock()
    held.entries.removeIf { now - it.value.handoff.createdAtMillis > ttlMillis }
    takenActors.entries.removeIf { now - it.value.second > ttlMillis }
  }

  companion object {
    const val DEFAULT_MAX_TOTAL_BYTES: Long = 64L * 1024 * 1024
    const val DEFAULT_MAX_PER_ACTOR: Int = 5
    private val RANDOM = SecureRandom()
  }
}
