package ee.schimke.composeai.simulator.launch

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.SocketChannel
import java.nio.file.Files
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse

class DataLayerHubTest {

  private fun send(out: DataOutputStream, json: String) {
    val bytes = json.toByteArray()
    out.writeInt(bytes.size)
    out.write(bytes)
    out.flush()
  }

  private fun read(input: DataInputStream): String {
    val bytes = ByteArray(input.readInt())
    input.readFully(bytes)
    return bytes.decodeToString()
  }

  @Test
  fun `a bye names the app that left, as a node can have several`() {
    DataLayerHub().start().use { hub ->
      val watch = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val phoneApp = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val watchIn = DataInputStream(watch.getInputStream())
      // Both connected before the hello, so the watch hears it and later the bye.
      while (hub.connected < 2) Thread.sleep(10)
      send(
        DataOutputStream(phoneApp.getOutputStream()),
        """{"type":"hello","from":"phone-sim","package":"com.a"}""",
      )
      assertEquals("""{"type":"hello","from":"phone-sim","package":"com.a"}""", read(watchIn))
      phoneApp.close()
      assertEquals("""{"type":"bye","from":"phone-sim","package":"com.a"}""", read(watchIn))
      watch.close()
    }
  }

  @Test
  fun `a hello reads its node and package`() {
    val hello = """{"type":"hello","from":"watch-sim","package":"com.w"}""".toByteArray()
    assertEquals("watch-sim", DataLayerHub.helloFrom(hello))
    assertEquals("com.w", DataLayerHub.helloPackage(hello))
    assertEquals(null, DataLayerHub.helloPackage("""{"type":"message"}""".toByteArray()))
  }

  @Test
  fun `a request to an app not running starts it and reaches it once it joins`() {
    val started = java.util.concurrent.CopyOnWriteArrayList<String>()
    DataLayerHub(
        startOnDemand = { pkg ->
          started += pkg
          pkg == "com.b"
        },
      )
      .start()
      .use { hub ->
        val a = Socket(InetAddress.getLoopbackAddress(), hub.port)
        val aOut = DataOutputStream(a.getOutputStream())
        send(aOut, """{"type":"hello","from":"com.a"}""")
        val request = """{"type":"request","from":"com.a","to":"com.b","id":1,"op":"ping"}"""
        send(aOut, request)
        send(aOut, """{"type":"request","from":"com.a","to":"com.b","id":2,"op":"ping"}""")
        while (started.isEmpty()) Thread.sleep(10)
        // Asked once, however many requests wait.
        assertEquals(listOf("com.b"), started.toList())
        val b = Socket(InetAddress.getLoopbackAddress(), hub.port)
        val bIn = DataInputStream(b.getInputStream())
        send(DataOutputStream(b.getOutputStream()), """{"type":"hello","from":"com.b"}""")
        assertEquals(request, read(bIn))
        assertEquals(
          """{"type":"request","from":"com.a","to":"com.b","id":2,"op":"ping"}""",
          read(bIn),
        )
        a.close()
        b.close()
      }
  }

  @Test
  fun `a request to an app the device cannot start goes out as before`() {
    DataLayerHub(startOnDemand = { false }).start().use { hub ->
      val a = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val c = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val cIn = DataInputStream(c.getInputStream())
      while (hub.connected < 2) Thread.sleep(10)
      val request = """{"type":"request","from":"com.a","to":"com.x","id":1,"op":"ping"}"""
      send(DataOutputStream(a.getOutputStream()), request)
      assertEquals(request, read(cIn))
      a.close()
      c.close()
    }
  }

  @Test
  fun `a hub listening on a Unix socket relays between it and its port`() {
    val dir = Files.createTempDirectory("hub").toFile()
    try {
      DataLayerHub().start().listenOn(java.io.File(dir, "dl.sock")).use { hub ->
        assertEquals(java.io.File(dir, "dl.sock").path, hub.address)
        val channel =
          SocketChannel.open(StandardProtocolFamily.UNIX).apply {
            connect(UnixDomainSocketAddress.of(hub.socket!!.toPath()))
          }
        val phone = Socket(InetAddress.getLoopbackAddress(), hub.port)
        while (hub.connected < 2) Thread.sleep(10)
        val toJailed =
          DataOutputStream(
            ee.schimke.composeai.simulator.launch.sandbox.ChannelStreams.output(channel),
          )
        val fromJailed =
          DataInputStream(
            ee.schimke.composeai.simulator.launch.sandbox.ChannelStreams.input(channel),
          )
        send(toJailed, """{"type":"hello","from":"watch-sim"}""")
        assertEquals(
          """{"type":"hello","from":"watch-sim"}""",
          read(DataInputStream(phone.getInputStream())),
        )
        send(DataOutputStream(phone.getOutputStream()), """{"type":"hello","from":"phone-sim"}""")
        assertEquals("""{"type":"hello","from":"phone-sim"}""", read(fromJailed))
        phone.close()
        channel.close()
      }
      assertFalse(java.io.File(dir, "dl.sock").exists(), "the socket goes with the hub")
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `a socket path too long to bind fails, and the hub can still listen on another`() {
    val dir = Files.createTempDirectory("hub").toFile()
    try {
      DataLayerHub().start().use { hub ->
        val long = java.io.File(dir, "d".repeat(120) + "/dl.sock")
        kotlin.test.assertFails { hub.listenOn(long) }
        assertEquals(null, hub.socket)
        // Nothing of the failed attempt is kept: a socket that fits binds afterwards.
        hub.listenOn(java.io.File(dir, "dl.sock"))
        assertEquals(java.io.File(dir, "dl.sock").path, hub.address)
      }
    } finally {
      dir.deleteRecursively()
    }
  }
}
