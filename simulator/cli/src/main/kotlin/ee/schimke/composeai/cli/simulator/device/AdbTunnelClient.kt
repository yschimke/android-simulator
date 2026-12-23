package ee.schimke.composeai.cli.simulator.device

import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.util.concurrent.ConcurrentHashMap

/**
 * The device's end of a host's adb tunnel (`AppSimulatorAdb`): this device runs in a jail whose
 * ports the host cannot reach, so it keeps one spare connection open to the host's [socket]. The
 * first byte on it says the host has taken it for an adb client: it is [serve]d, and another spare
 * is opened.
 */
internal class AdbTunnelClient(
  private val socket: File,
  private val serve: (InputStream, OutputStream) -> Unit,
  private val log: (String) -> Unit = {},
) : AutoCloseable {
  private val open = ConcurrentHashMap.newKeySet<SocketChannel>()
  @Volatile private var closed = false

  fun start(): AdbTunnelClient {
    spare()
    return this
  }

  private fun spare() {
    if (closed) return
    Thread(
        {
          val channel =
            try {
              SocketChannel.open(StandardProtocolFamily.UNIX).also {
                it.connect(UnixDomainSocketAddress.of(socket.toPath()))
              }
            } catch (e: IOException) {
              // The host has gone, or never listened: there is nobody to serve.
              log("could not connect to $socket: ${e.message}")
              return@Thread
            }
          open += channel
          try {
            if (!closed) use(channel)
          } finally {
            open -= channel
            runCatching { channel.close() }
          }
        },
        "adb-tunnel",
      )
      .apply {
        isDaemon = true
        start()
      }
  }

  private fun use(channel: SocketChannel) {
    val first = ByteArray(1)
    val taken =
      try {
        channel.read(ByteBuffer.wrap(first)) == 1
      } catch (_: IOException) {
        false
      }
    // Taken, or dropped unused (a client that left before it spoke): either way the next one is
    // needed. A host that drops every one of them is asked again only so often.
    if (!taken) Thread.sleep(RETRY_MILLIS)
    spare()
    if (taken)
      serve(java.io.SequenceInputStream(first.inputStream(), input(channel)), output(channel))
  }

  override fun close() {
    closed = true
    open.forEach { runCatching { it.close() } }
  }

  // Not `Channels.newInputStream`, which on Java before 19 holds the channel's lock while it waits
  // and so stops the writer.
  private fun input(channel: SocketChannel): InputStream =
    object : InputStream() {
      override fun read(): Int {
        val one = ByteArray(1)
        return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
      }

      override fun read(b: ByteArray, off: Int, len: Int): Int =
        if (len == 0) 0 else channel.read(ByteBuffer.wrap(b, off, len))
    }

  private fun output(channel: SocketChannel): OutputStream =
    object : OutputStream() {
      override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

      override fun write(b: ByteArray, off: Int, len: Int) {
        val buffer = ByteBuffer.wrap(b, off, len)
        while (buffer.hasRemaining()) channel.write(buffer)
      }
    }

  private companion object {
    const val RETRY_MILLIS = 200L
  }
}
