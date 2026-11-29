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
import kotlin.test.assertTrue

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

  /** A Unix-socket client of [hub]. */
  private fun unixClient(hub: DataLayerHub): SocketChannel =
    SocketChannel.open(StandardProtocolFamily.UNIX).apply {
      connect(UnixDomainSocketAddress.of(hub.socket!!.toPath()))
    }

  @Test
  fun `a hub on its Unix socket alone opens no loopback port`() {
    val dir = Files.createTempDirectory("hub").toFile()
    try {
      DataLayerHub().startOn(java.io.File(dir, "bus.sock")).use { hub ->
        assertEquals(-1, hub.port, "nothing on the host's loopback for a sandboxed session")
        assertEquals(java.io.File(dir, "bus.sock").path, hub.address)
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `connections past the limit, and ones that never say hello, are closed`() {
    val dir = Files.createTempDirectory("hub").toFile()
    try {
      DataLayerHub(maxConnections = 2).startOn(java.io.File(dir, "bus.sock")).use { hub ->
        hub.helloDeadlineMillis = 300
        val first = unixClient(hub)
        val second = unixClient(hub)
        while (hub.connected < 2) Thread.sleep(10)
        val third = unixClient(hub)
        // The third is closed at once: its read ends.
        assertEquals(-1, third.read(java.nio.ByteBuffer.allocate(1)))
        assertEquals(2, hub.connected)
        send(
          DataOutputStream(
            ee.schimke.composeai.simulator.launch.sandbox.ChannelStreams.output(first),
          ),
          """{"type":"hello","from":"com.a"}""",
        )
        // The second said nothing, and is closed at the deadline; the first stays.
        val deadline = System.currentTimeMillis() + 5_000
        while (hub.connected > 1 && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(1, hub.connected)
        listOf(first, second, third).forEach { it.close() }
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `a frame is read as its bytes arrive, not allocated from its length`() {
    val dir = Files.createTempDirectory("hub").toFile()
    try {
      DataLayerHub().startOn(java.io.File(dir, "bus.sock")).use { hub ->
        // Fifty connections each announcing the largest frame and sending four bytes of it: read
        // whole on announcement, 3 GB of this process's heap (audit H2).
        val clients =
          (1..50).map {
            unixClient(hub).also { channel ->
              val out =
                DataOutputStream(
                  ee.schimke.composeai.simulator.launch.sandbox.ChannelStreams.output(channel),
                )
              out.writeInt(DataLayerHub.MAX_FRAME)
              out.write(byteArrayOf(1, 2, 3, 4))
              out.flush()
            }
          }
        Thread.sleep(300)
        val runtime = Runtime.getRuntime()
        assertTrue(
          runtime.totalMemory() - runtime.freeMemory() < 1L shl 30,
          "${(runtime.totalMemory() - runtime.freeMemory()) shr 20} MB in use",
        )
        clients.forEach { it.close() }
      }
    } finally {
      dir.deleteRecursively()
    }
  }

  @Test
  fun `requests held for an app that never joins are bounded`() {
    DataLayerHub(startOnDemand = { true }).start().use { hub ->
      val a = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val out = DataOutputStream(a.getOutputStream())
      send(out, """{"type":"hello","from":"com.a"}""")
      val padding = "x".repeat(64 * 1024)
      // 8 MB of requests for an app that is "starting" and never says hello.
      repeat(128) { send(out, """{"type":"request","to":"com.never","id":$it,"p":"$padding"}""") }
      // A frame after them reaching another peer: every request before it has been held or
      // dropped, since one connection's frames are handled in order.
      val c = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val cIn = DataInputStream(c.getInputStream())
      send(DataOutputStream(c.getOutputStream()), """{"type":"hello","from":"com.c"}""")
      while (hub.connected < 2) Thread.sleep(10)
      Thread.sleep(100)
      send(out, """{"type":"message","from":"com.a","marker":true}""")
      while ("marker" !in read(cIn)) Unit
      val b = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val bIn = DataInputStream(b.getInputStream())
      send(DataOutputStream(b.getOutputStream()), """{"type":"hello","from":"com.never"}""")
      // What was held reaches it, up to the cap, and the rest was dropped.
      var heard = 0
      b.soTimeout = 2_000
      runCatching {
        while (true) {
          read(bIn)
          heard++
        }
      }
      assertTrue(heard in 1 until 128, "$heard")
      a.close()
      b.close()
      c.close()
    }
  }
}
