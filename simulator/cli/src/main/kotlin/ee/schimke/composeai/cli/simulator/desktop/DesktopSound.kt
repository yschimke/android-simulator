package ee.schimke.composeai.cli.simulator.desktop

import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * The app's sound on this computer's speakers, played by the shell because the sandbox around the
 * app has none: the samples come over the control channel (`audio`'s `pull`), as they do to a
 * session's page in the browser.
 */
internal class DesktopSound(
  private val send: (JsonObject) -> CompletableFuture<JsonObject>,
  private val log: (String) -> Unit,
  private val speaker: (rate: Int, channels: Int) -> HostSpeaker = { rate, channels ->
    HostSpeaker(rate, channels)
  },
) : AutoCloseable {
  @Volatile private var closed = false
  private var player: Thread? = null

  /** The app runs: from now on it is heard. */
  @Synchronized
  fun start() {
    if (player == null && !closed) {
      player = thread(isDaemon = true, name = "desktop-sound") { listen() }
    }
  }

  private fun listen() {
    var out: HostSpeaker? = null
    var seq = -1L
    try {
      while (!closed) {
        val sound =
          try {
            send(pull(seq)).get(ANSWER_SECONDS, TimeUnit.SECONDS)
          } catch (e: java.util.concurrent.ExecutionException) {
            // Launched without sound, or an apksim that has none to give.
            log("android-simulator: no sound: ${e.cause?.message ?: e.message}")
            return
          } catch (_: java.util.concurrent.TimeoutException) {
            continue
          }
        seq = (sound["seq"] as? JsonPrimitive)?.longOrNull ?: seq
        val muted = (sound["muted"] as? JsonPrimitive)?.booleanOrNull == true
        (sound["pcmBase64"] as? JsonPrimitive)
          ?.contentOrNull
          ?.takeUnless { muted }
          ?.let { pcm ->
            val rate = (sound["sampleRate"] as? JsonPrimitive)?.intOrNull ?: return
            val channels = (sound["channels"] as? JsonPrimitive)?.intOrNull ?: return
            val to = out ?: speaker(rate, channels).also { out = it }
            to.play(Base64.getDecoder().decode(pcm))
            to.unavailable?.let {
              log("android-simulator: no sound: this computer's speakers: $it")
              return
            }
          }
        Thread.sleep(EVERY_MS)
      }
    } catch (_: InterruptedException) {
      // Closed.
    } finally {
      out?.close()
    }
  }

  @Synchronized
  override fun close() {
    closed = true
    player?.interrupt()
  }

  private companion object {
    const val EVERY_MS = 40L
    const val ANSWER_SECONDS = 30L

    fun pull(since: Long): JsonObject = buildJsonObject {
      put("cmd", "audio")
      put("pull", true)
      put("sinceSeq", since)
      put("pcm", true)
    }
  }
}
