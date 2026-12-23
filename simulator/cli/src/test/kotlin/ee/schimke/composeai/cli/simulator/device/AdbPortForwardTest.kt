package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.ApkFormFactor
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.File
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue

class AdbPortForwardTest {

  private fun freePort(): Int =
    ServerSocket(0, 1, InetAddress.getLoopbackAddress()).use { it.localPort }

  private fun withDeviceServer(block: (AdbDeviceServer, DeviceServices) -> Unit) {
    val dir = Files.createTempDirectory("adb-fwd-test").toFile()
    val consolePort = freePort()
    val config =
      VirtualDevice.Config(
        formFactor = ApkFormFactor.PHONE,
        sdk = 35,
        consolePort = consolePort,
        avdName = "Adb_Forward_Test",
        dir = dir,
        systemApk = File(dir, "system.apk"),
        widthPx = 1080,
        heightPx = 2400,
        densityDpi = 420,
      )
    val device =
      VirtualDevice(
        config = config,
        simulatorCommand = { listOf("true") },
        onLine = {},
        log = {},
      )
    val services = DeviceServices(device)
    val server = AdbDeviceServer(freePort(), device::banner, services::resolve).start()
    try {
      block(server, services)
    } finally {
      services.close()
      server.close()
      device.stop()
      dir.deleteRecursively()
    }
  }

  private fun handshake(input: DataInputStream, output: BufferedOutputStream) {
    AdbWire.write(
      output,
      AdbWire.Message(
        AdbWire.A_CNXN,
        AdbWire.VERSION,
        AdbWire.MAX_PAYLOAD,
        "host::\u0000".toByteArray(),
      ),
    )
    val reply = AdbWire.read(input)
    assertEquals(AdbWire.A_CNXN, reply.command)
  }

  private fun openAndReadAll(
    input: DataInputStream,
    output: BufferedOutputStream,
    hostStreamId: Int,
    service: String,
  ): String {
    AdbWire.write(
      output,
      AdbWire.Message(AdbWire.A_OPEN, hostStreamId, 0, (service + "\u0000").toByteArray()),
    )
    val ok = AdbWire.read(input)
    assertEquals(AdbWire.A_OKAY, ok.command)
    val deviceStreamId = ok.arg0
    val bytes = java.io.ByteArrayOutputStream()
    while (true) {
      val msg = AdbWire.read(input)
      when (msg.command) {
        AdbWire.A_WRTE -> {
          bytes.write(msg.data)
          AdbWire.write(output, AdbWire.Message(AdbWire.A_OKAY, hostStreamId, deviceStreamId))
        }
        AdbWire.A_CLSE -> break
      }
    }
    return bytes.toString(Charsets.UTF_8)
  }

  @Test
  fun `a tcp stream is refused while nothing listens on its port, and accepted once it does`() =
    withDeviceServer { server, _ ->
      val port = freePort()
      Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
        socket.soTimeout = 10_000
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = BufferedOutputStream(socket.getOutputStream())
        handshake(input, output)
        fun open(id: Int): AdbWire.Message {
          AdbWire.write(
            output,
            AdbWire.Message(AdbWire.A_OPEN, id, 0, "tcp:$port\u0000".toByteArray()),
          )
          return AdbWire.read(input)
        }

        val refused = open(10)
        assertEquals(AdbWire.A_CLSE, refused.command)
        assertEquals(0, refused.arg0)
        assertEquals(10, refused.arg1)

        ServerSocket(port, 1, InetAddress.getLoopbackAddress()).use {
          val accepted = open(11)
          assertEquals(AdbWire.A_OKAY, accepted.command)
          assertEquals(11, accepted.arg1)
        }
      }
    }

  @Test
  fun `tcp service bridges adb forward connections to loopback port`() =
    withDeviceServer { server, _ ->
      val echoServer = ServerSocket(0, 1, InetAddress.getLoopbackAddress())
      val echoThread = Thread {
        echoServer.use { ss ->
          ss.accept().use { s ->
            val buf = ByteArray(1024)
            val n = s.getInputStream().read(buf)
            if (n > 0) {
              s.getOutputStream().write(("echo:" + String(buf, 0, n)).toByteArray())
              s.getOutputStream().flush()
            }
          }
        }
      }
        .apply {
          isDaemon = true
          start()
        }

      Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = BufferedOutputStream(socket.getOutputStream())
        handshake(input, output)

        AdbWire.write(
          output,
          AdbWire.Message(AdbWire.A_OPEN, 10, 0, "tcp:${echoServer.localPort}\u0000".toByteArray()),
        )
        val ok = AdbWire.read(input)
        assertEquals(AdbWire.A_OKAY, ok.command)
        val deviceId = ok.arg0

        AdbWire.write(output, AdbWire.Message(AdbWire.A_WRTE, 10, deviceId, "ping".toByteArray()))
        var response = ""
        while (response != "echo:ping") {
          val msg = AdbWire.read(input)
          when (msg.command) {
            AdbWire.A_WRTE -> {
              response += String(msg.data, Charsets.UTF_8)
              AdbWire.write(output, AdbWire.Message(AdbWire.A_OKAY, 10, deviceId))
            }
            AdbWire.A_OKAY -> Unit
            AdbWire.A_CLSE -> break
          }
        }
        assertEquals("echo:ping", response)
        AdbWire.write(output, AdbWire.Message(AdbWire.A_CLSE, 10, deviceId))
      }
      echoThread.join(2_000)
    }

  @Test
  fun `reverse service manages listeners and tunnels reverse TCP connections back to host`() =
    withDeviceServer { server, _ ->
      Socket(InetAddress.getLoopbackAddress(), server.port).use { socket ->
        val input = DataInputStream(socket.getInputStream().buffered())
        val output = BufferedOutputStream(socket.getOutputStream())
        handshake(input, output)

        // 1. Dynamic port (tcp:0) reverse forward.
        val dynReply = openAndReadAll(input, output, 1, "reverse:forward:tcp:0;tcp:9090")
        assertTrue(dynReply.startsWith("OKAY"), dynReply)
        val len = dynReply.substring(4, 8).toInt(16)
        val assignedPort = dynReply.substring(8, 8 + len).toInt()
        assertTrue(assignedPort in 1..65535)

        // 2. norebind rejects rebinding an existing listener.
        val norebindReply =
          openAndReadAll(input, output, 2, "reverse:forward:norebind:tcp:$assignedPort;tcp:9091")
        assertTrue(norebindReply.startsWith("FAIL"), norebindReply)

        // 3. list-forward reports the active listener (raw 4-hex-digit length + body, no OKAY).
        val listReply = openAndReadAll(input, output, 3, "reverse:list-forward")
        val listLen = listReply.substring(0, 4).toInt(16)
        val listBody = listReply.substring(4)
        assertEquals(listLen, listBody.toByteArray().size)
        assertTrue("tcp:$assignedPort tcp:9090" in listBody, listReply)

        // 4. Connecting to the reversed device port triggers device-initiated OPEN("tcp:9090").
        val clientReply = AtomicReference<String>()
        val clientDone = CountDownLatch(1)
        Thread {
          try {
            Socket(InetAddress.getLoopbackAddress(), assignedPort).use { client ->
              client.getOutputStream().write("hello-host".toByteArray())
              client.getOutputStream().flush()
              val buf = ByteArray(64)
              val n = client.getInputStream().read(buf)
              clientReply.set(if (n > 0) String(buf, 0, n, Charsets.UTF_8) else "")
            }
          } finally {
            clientDone.countDown()
          }
        }
          .apply {
            isDaemon = true
            start()
          }

        val openMsg = AdbWire.read(input)
        assertEquals(AdbWire.A_OPEN, openMsg.command)
        assertEquals("tcp:9090", AdbWire.service(openMsg.data))
        val devStreamId = openMsg.arg0
        val hostStreamId = 77
        AdbWire.write(output, AdbWire.Message(AdbWire.A_OKAY, hostStreamId, devStreamId))

        val dataMsg = AdbWire.read(input)
        assertEquals(AdbWire.A_WRTE, dataMsg.command)
        assertEquals("hello-host", String(dataMsg.data, Charsets.UTF_8))
        AdbWire.write(output, AdbWire.Message(AdbWire.A_OKAY, hostStreamId, devStreamId))

        AdbWire.write(
          output,
          AdbWire.Message(AdbWire.A_WRTE, hostStreamId, devStreamId, "hello-device".toByteArray()),
        )
        assertEquals(AdbWire.A_OKAY, AdbWire.read(input).command)
        AdbWire.write(output, AdbWire.Message(AdbWire.A_CLSE, hostStreamId, devStreamId))

        assertTrue(clientDone.await(5, TimeUnit.SECONDS))
        assertEquals("hello-device", clientReply.get())

        // Drain device CLSE if queued before sending killforward.
        val afterClose = AdbWire.read(input)
        assertEquals(AdbWire.A_CLSE, afterClose.command)

        // 5. killforward removes the listener; removing again fails cleanly.
        assertEquals(
          "OKAY",
          openAndReadAll(input, output, 4, "reverse:killforward:tcp:$assignedPort"),
        )
        assertTrue(
          openAndReadAll(input, output, 5, "reverse:killforward:tcp:$assignedPort")
            .startsWith("FAIL"),
        )

        // 6. killforward-all clears all listeners.
        assertEquals("OKAY", openAndReadAll(input, output, 6, "reverse:killforward-all"))
        assertEquals("0000", openAndReadAll(input, output, 7, "reverse:list-forward"))
      }
    }

  @Test
  fun `reversed connections are opened on the host in the order they were made`() =
    withDeviceServer { server, _ ->
      Socket(InetAddress.getLoopbackAddress(), server.port).use { host ->
        host.soTimeout = 5_000
        val input = DataInputStream(host.getInputStream().buffered())
        val output = BufferedOutputStream(host.getOutputStream())
        handshake(input, output)
        val reply = openAndReadAll(input, output, 1, "reverse:forward:tcp:0;tcp:9090")
        val port = reply.substring(8, 8 + reply.substring(4, 8).toInt(16)).toInt()
        val clients =
          List(2) { n ->
            Socket(InetAddress.getLoopbackAddress(), port).also { it.getOutputStream().write(n) }
          }
        // The second waits for the host to take the first, whatever it has to say.
        val first = AdbWire.read(input)
        assertEquals(AdbWire.A_OPEN, first.command)
        host.soTimeout = 300
        assertFailsWith<java.net.SocketTimeoutException> {
          input.mark(1)
          input.read()
        }
        host.soTimeout = 5_000
        AdbWire.write(output, AdbWire.Message(AdbWire.A_OKAY, 2, first.arg0))
        val rest = List(2) { AdbWire.read(input) }
        val second = rest.single { it.command == AdbWire.A_OPEN }
        val said = rest.single { it.command == AdbWire.A_WRTE }
        assertEquals(first.arg0, said.arg0)
        assertEquals(listOf<Byte>(0), said.data.toList())
        AdbWire.write(output, AdbWire.Message(AdbWire.A_OKAY, 3, second.arg0))
        assertEquals(listOf<Byte>(1), AdbWire.read(input).data.toList())
        clients.forEach { it.close() }
      }
    }

  @Test
  fun `reverse listeners close and unregister when their ADB transport disconnects`() =
    withDeviceServer { server, _ ->
      val assignedPort: Int
      Socket(InetAddress.getLoopbackAddress(), server.port).use { first ->
        val input = DataInputStream(first.getInputStream().buffered())
        val output = BufferedOutputStream(first.getOutputStream())
        handshake(input, output)
        val dynReply = openAndReadAll(input, output, 1, "reverse:forward:tcp:0;tcp:9090")
        assertTrue(dynReply.startsWith("OKAY"), dynReply)
        val len = dynReply.substring(4, 8).toInt(16)
        assignedPort = dynReply.substring(8, 8 + len).toInt()
      }

      // After the first connection drops, a second connection should see no stale listener
      // and be able to rebind the same port with norebind.
      val deadline = System.currentTimeMillis() + 3_000
      Socket(InetAddress.getLoopbackAddress(), server.port).use { second ->
        val input = DataInputStream(second.getInputStream().buffered())
        val output = BufferedOutputStream(second.getOutputStream())
        handshake(input, output)
        var listReply = ""
        var id = 1
        while (System.currentTimeMillis() < deadline) {
          listReply = openAndReadAll(input, output, id++, "reverse:list-forward")
          if (listReply == "0000") break
          Thread.sleep(25)
        }
        assertEquals("0000", listReply)
        val rebind =
          openAndReadAll(input, output, id, "reverse:forward:norebind:tcp:$assignedPort;tcp:9092")
        assertTrue(rebind.startsWith("OKAY"), rebind)
      }
    }
}
