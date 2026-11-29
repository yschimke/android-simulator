package ee.schimke.composeai.simulator.launch.sandbox

import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.channels.ByteChannel

/**
 * Streams over a channel that one thread can read while another writes. `Channels.newInputStream`
 * and `newOutputStream` both hold a selectable channel's blocking lock while they block, so a
 * reader waiting for the next bytes kept the writer from sending the reply that would bring them: a
 * TLS handshake through the proxy stalled until it timed out.
 */
internal object ChannelStreams {
  fun input(channel: ByteChannel): InputStream =
    object : InputStream() {
      override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int {
        if (len == 0) return 0
        return channel.read(ByteBuffer.wrap(b, off, len))
      }
    }

  fun output(channel: ByteChannel): OutputStream =
    object : OutputStream() {
      override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

      override fun write(b: ByteArray, off: Int, len: Int) {
        val buffer = ByteBuffer.wrap(b, off, len)
        while (buffer.hasRemaining()) channel.write(buffer)
      }
    }
}
