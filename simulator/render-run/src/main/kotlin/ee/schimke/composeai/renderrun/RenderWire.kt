package ee.schimke.composeai.renderrun

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.security.MessageDigest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject

/**
 * The frames `render-run exec` (host) and `render-run serve` (guest) exchange over one Unix socket
 * (vsock in between): a big-endian length, then that many bytes of one JSON object. A length is
 * checked against [MAX_FRAME] before anything is allocated for it, so neither side can be made to
 * hold more than that per frame by a peer it does not trust.
 *
 * One connection is one session. It opens with requests answered in order (`hello`, `have`, `put`,
 * `exec`, each replied to with `ok`), and once `exec` is answered it becomes a stream of typed
 * frames (`t`) in both directions: stdin, stdout, stderr, files of the mirrored work directory, and
 * the exit. Closing the connection ends the session and kills what it started.
 */
internal object RenderWire {
  const val VERSION: Int = 1

  /** Large enough for one [CHUNK] in base64 and its envelope, and no larger. */
  const val MAX_FRAME: Int = 4 * 1024 * 1024

  /** Bytes of a file per frame, before base64. */
  const val CHUNK: Int = 1024 * 1024

  val json: Json = Json {
    ignoreUnknownKeys = true
    encodeDefaults = true
  }

  fun write(out: DataOutputStream, frame: JsonObject) {
    val bytes = frame.toString().toByteArray(Charsets.UTF_8)
    require(bytes.size <= MAX_FRAME) { "a render-run frame is at most $MAX_FRAME bytes" }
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
    if (length < 0 || length > MAX_FRAME) throw IOException("bad render-run frame length $length")
    val bytes = ByteArray(length)
    input.readFully(bytes)
    return json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
      ?: throw IOException("a render-run frame is a JSON object")
  }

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

  private val SHA256 = Regex("[0-9a-f]{64}")

  fun requireSha(value: String): String = value.also {
    require(SHA256.matches(it)) { "a SHA-256 is 64 lower-case hex digits" }
  }

  fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(64 * 1024)
      while (true) {
        val n = input.read(buffer)
        if (n < 0) break
        digest.update(buffer, 0, n)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }

  /**
   * A path relative to a mirrored work directory, as it may cross the wire: non-empty segments
   * separated by `/`, none of them `.` or `..`. Null when [rel] is anything else.
   */
  fun safeRelative(rel: String): String? {
    if (rel.isEmpty() || rel.length > 4096 || rel.startsWith("/") || rel.contains('\u0000')) {
      return null
    }
    val segments = rel.split('/')
    if (segments.any { it.isEmpty() || it == "." || it == ".." }) return null
    return rel
  }
}
