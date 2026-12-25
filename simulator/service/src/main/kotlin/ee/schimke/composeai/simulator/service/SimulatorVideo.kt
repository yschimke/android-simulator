package ee.schimke.composeai.simulator.service

import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The newest H.264 access units of one display ([SimulatorSessions.video]), kept for the viewers
 * who have not had them: a unit cannot be left out, since each needs those before it back to a key
 * one. Guarded by the device's frame lock.
 */
internal class SimulatorVideo {
  private val units = ArrayDeque<SimulatorSessions.Frame>()
  private var bytes = 0L

  val newest: SimulatorSessions.Frame?
    get() = units.lastOrNull()

  var takenAtMillis = 0L
  var dirtyVersion = 0L

  fun add(unit: SimulatorSessions.Frame) {
    if (unit.key) {
      units.clear()
      bytes = 0
    }
    units += unit
    bytes += unit.pngBase64.length
    while (units.size > 1 && (units.size > MAX_UNITS || bytes > MAX_CHARS)) {
      bytes -= units.removeFirst().pngBase64.length
    }
  }

  /**
   * What a viewer with the units up to [seq] (null for none) needs to have them all, or null when
   * that takes a new key unit: it is too far behind, or new and the last key one is old.
   */
  fun after(seq: Long?): List<SimulatorSessions.Frame>? {
    val at = if (seq == null) -1 else units.indexOfFirst { it.seq == seq }
    if (at >= 0) return units.drop(at + 1)
    val first = units.firstOrNull() ?: return null
    // From the key unit on, for one that was up to date before it, or a short way in.
    return units.toList().takeIf { first.key && it.size <= MAX_REPLAY }
  }

  internal companion object {
    const val MAX_UNITS = 60
    /** Of base64: about 1.5 MB of video. */
    const val MAX_CHARS = 2_000_000L
    /**
     * About a second of movement, which a decoder is through at once. It is also how often viewers
     * can have a new key unit made, each a start of the encoder.
     */
    const val MAX_REPLAY = 30
  }
}

/**
 * The frames sent to a viewer that acknowledges each once it is drawn, and whether another may go:
 * a slow page or network gets fewer frames, not late ones. Images go [maxImages] at a time. Video
 * units are small, so more of them may be on their way, which a distant viewer needs for a smooth
 * picture, until they add up to [MAX_VIDEO_BYTES].
 */
internal class FrameWindow(
  private val maxImages: Int,
  private val ackTimeoutMillis: Long = ACK_TIMEOUT_MILLIS,
) {
  private class Sent(val seq: Long, val bytes: Int, val video: Boolean)

  private val unacked = ArrayDeque<Sent>()
  private var lastSentAt = 0L

  @Synchronized
  fun sent(frame: SimulatorSessions.Frame, now: Long) {
    unacked += Sent(frame.seq, frame.bytes.size, frame.codec == SimulatorSessions.VIDEO_CODEC)
    lastSentAt = now
  }

  /** The viewer has drawn [seq], and so is done with those before it. */
  @Synchronized
  fun acked(seq: Long) {
    unacked.removeAll { it.seq <= seq }
  }

  /** Whether to wait for an acknowledgement; one that has not come for a while is given up on. */
  @Synchronized
  fun full(now: Long): Boolean {
    val images = unacked.count { !it.video }
    val full =
      images >= maxImages ||
        unacked.size >= maxImages && unacked.sumOf { it.bytes } >= MAX_VIDEO_BYTES ||
        unacked.size >= maxImages * VIDEO_PER_IMAGE
    if (full && now - lastSentAt >= ackTimeoutMillis) {
      unacked.clear()
      return false
    }
    return full
  }

  internal companion object {
    const val MAX_VIDEO_BYTES = 128 * 1024
    const val VIDEO_PER_IMAGE = 4
    const val ACK_TIMEOUT_MILLIS = 800L
  }
}

/**
 * The moving screens of [session] as one socket's client is sent them: which units it has, and
 * whether it takes any.
 */
internal class ClientVideo(
  private val sessions: SimulatorSessions,
  private val session: SimulatorSessions.Session,
) {
  @Volatile private var wanted = false
  private val restart = ConcurrentHashMap.newKeySet<String>()
  private val sent = HashMap<Pair<SimulatorDevice, Int?>, Long>()

  /** The client's `hello`: one whose decoder fails says another, without the codec. */
  fun hello(message: JsonObject, binary: Boolean) {
    val codecs = (message["codecs"] as? JsonArray).orEmpty()
    // Binary messages alone say which unit a decoder can start from.
    wanted = binary && codecs.any { it == JsonPrimitive(SimulatorSessions.VIDEO_CODEC) }
  }

  /**
   * A `requestFrame` whose `video` names a display, as `phone` or `phone@1`: its decoder is new, or
   * lost its place, and must be sent a key unit. False for any other `requestFrame`.
   */
  fun restarts(message: JsonObject): Boolean {
    val asked = (message["video"] as? JsonPrimitive)?.contentOrNull ?: return false
    val shown =
      session.devices.flatMap { device ->
        sessions.sideDisplays(session, device).map { name(device, it.id) } + name(device, null)
      }
    if (asked in shown) restart += asked
    return true
  }

  /**
   * The units to send now of [device]'s screen, or of its [side] display: none when nothing
   * changed, null when it goes as an image, because it rests or the client takes no video. From one
   * coroutine, which sends them all.
   */
  suspend fun units(device: SimulatorDevice, side: Int?): List<SimulatorSessions.Frame>? {
    if (!wanted || !sessions.isActive(session, device)) return null
    val key = device to side
    if (restart.remove(name(device, side))) sent.remove(key)
    val units =
      withContext(Dispatchers.IO) {
        runCatching { sessions.video(session, device, sent[key], side) }.getOrNull()
      }
    units?.lastOrNull()?.let { sent[key] = it.seq }
    return units
  }

  private fun name(device: SimulatorDevice, display: Int?): String =
    if (display == null) device.id else "${device.id}@$display"
}
