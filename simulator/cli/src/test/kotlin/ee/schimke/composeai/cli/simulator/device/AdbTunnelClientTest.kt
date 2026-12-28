package ee.schimke.composeai.cli.simulator.device

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ServerSocketChannel
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.Path
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull

/**
 * The device's end of a host's adb tunnel: one spare connection, always, and each used one served.
 */
val AdbTunnelClientTest by testSuite {
  testFixture { AdbTunnelClientFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("a spare is served from its first byte, and another takes its place") {
        AdbTunnelClient(
            socket,
            { input, output ->
              val got = input.readNBytes(4)
              output.write(got.reversedArray())
            },
          )
          .start()
          .use {
            val first = next()
            assertNull(arrived.poll(300, TimeUnit.MILLISECONDS), "one spare, until it is used")
            first.write(ByteBuffer.wrap("CNXN".toByteArray()))
            val second = next()
            val reply = ByteBuffer.allocate(4)
            while (reply.hasRemaining() && first.read(reply) >= 0) Unit
            assertEquals("NXNC", String(reply.array()))

            // Dropped before it was used: replaced all the same.
            second.close()
            next()
          }
      }

      test("with no host to call it gives up") {
        closeHost()
        val said = LinkedBlockingQueue<String>()
        AdbTunnelClient(socket, { _, _ -> }) { said += it }
          .start()
          .use {
            assertNotNull(said.poll(5, TimeUnit.SECONDS))
            assertNull(said.poll(500, TimeUnit.MILLISECONDS))
          }
      }
    }
}

private class AdbTunnelClientFixture {
  val dir: File = Files.createTempDirectory(Path.of("/tmp"), "adb").toFile()

  val socket = File(dir, "adb.sock")

  val host =
    ServerSocketChannel.open(StandardProtocolFamily.UNIX)
      .bind(UnixDomainSocketAddress.of(socket.toPath()))

  val arrived = LinkedBlockingQueue<SocketChannel>()

  private val accepting =
    thread(isDaemon = true) {
      while (true) arrived += runCatching { host.accept() }.getOrNull() ?: break
    }

  /**
   * Closed, and out of its last `accept`: until that returns the kernel still listens, and a client
   * that connects meanwhile is taken and never answered.
   */
  fun closeHost() {
    host.close()
    accepting.join()
  }

  fun cleanUp() {
    closeHost()
    dir.deleteRecursively()
  }

  fun next() = assertNotNull(arrived.poll(5, TimeUnit.SECONDS), "a spare connection")
}
