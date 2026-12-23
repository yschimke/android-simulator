package ee.schimke.composeai.simulator.service

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The frames `sim-web` and `sim-run` exchange over the runner's Unix socket: a big-endian length,
 * then that many bytes of one JSON object. A frame is read against [MAX_FRAME] *before* anything is
 * allocated for it, so neither side can be made to allocate more by a length it did not send.
 *
 * Requests carry `id` and `op`; replies carry the same `id` and either `ok: true` with a `result`,
 * or `ok: false` with an `error`. The runner also sends unasked frames with `type`: a session's
 * `event` and its `exit`.
 */
internal object RunnerWire {
  /**
   * Large enough for a screenshot (a PNG in base64) and an APK chunk, and no larger: a runner that
   * an app has taken over still cannot make `sim-web` hold more than this per frame.
   */
  const val MAX_FRAME: Int = 16 * 1024 * 1024

  /** The bytes of an APK sent per `apkChunk`, before base64. */
  const val APK_CHUNK: Int = 1024 * 1024

  val json: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun write(out: DataOutputStream, frame: JsonObject) {
    val bytes = frame.toString().toByteArray(Charsets.UTF_8)
    require(bytes.size <= MAX_FRAME) { "a runner frame is at most $MAX_FRAME bytes" }
    synchronized(out) {
      out.writeInt(bytes.size)
      out.write(bytes)
      out.flush()
    }
  }

  /** The next frame, or null at the end of the stream. */
  fun read(input: DataInputStream): JsonObject? {
    val length =
      try {
        input.readInt()
      } catch (_: EOFException) {
        return null
      }
    if (length < 0 || length > MAX_FRAME) throw IOException("bad runner frame length $length")
    val bytes = ByteArray(length)
    input.readFully(bytes)
    return json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
      ?: throw IOException("a runner frame is a JSON object")
  }

  /**
   * Carries bytes both ways between two connections until either ends, then closes both. Each way
   * waits for its reader, so neither side can make this one hold more than a buffer.
   */
  fun relay(aIn: InputStream, a: SocketChannel, b: SocketChannel) {
    val back = Thread({ pump(input(b), output(a), a, b) }, "sim-run-adb")
    back.isDaemon = true
    back.start()
    pump(aIn, output(b), a, b)
    back.join()
  }

  private fun pump(from: InputStream, to: OutputStream, vararg ends: SocketChannel) {
    try {
      from.copyTo(to, RELAY_BUFFER)
    } catch (_: IOException) {
      // Either end has gone.
    } finally {
      ends.forEach { runCatching { it.close() } }
    }
  }

  private const val RELAY_BUFFER = 64 * 1024

  /**
   * A channel's streams, read by one thread while another writes: `Channels.newInputStream` holds
   * the channel's blocking lock while it waits, which would stop the writer.
   */
  fun input(channel: SocketChannel): InputStream =
    object : InputStream() {
      override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int =
        if (len == 0) 0 else channel.read(ByteBuffer.wrap(b, off, len))
    }

  fun output(channel: SocketChannel): OutputStream =
    object : OutputStream() {
      override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

      override fun write(b: ByteArray, off: Int, len: Int) {
        val buffer = ByteBuffer.wrap(b, off, len)
        while (buffer.hasRemaining()) channel.write(buffer)
      }
    }
}
