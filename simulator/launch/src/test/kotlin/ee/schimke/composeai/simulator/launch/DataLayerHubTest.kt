package ee.schimke.composeai.simulator.launch

import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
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
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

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

  /** The next frame [input] reads that is not a `hello`: the others' joins race what is tested. */
  private fun readPastHellos(input: DataInputStream): String {
    while (true) read(input)
      .takeIf { "\"type\":\"hello\"" !in it }
      ?.let {
        return it
      }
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
  fun `a request starts its app even when other frames already wait for it`() {
    val started = java.util.concurrent.CopyOnWriteArrayList<String>()
    DataLayerHub(
        startOnDemand = { pkg ->
          started += pkg
          true
        },
      )
      .start()
      .use { hub ->
        hub.helloDeadlineMillis = 500
        val a = Socket(InetAddress.getLoopbackAddress(), hub.port)
        val aOut = DataOutputStream(a.getOutputStream())
        send(aOut, """{"type":"hello","from":"com.a"}""")
        // A frame that is not a request is held, and starts nothing.
        val message = """{"type":"message","from":"com.a","to":"com.b","path":"/ping"}"""
        send(aOut, message)
        val request = """{"type":"request","from":"com.a","to":"com.b","id":1,"op":"ping"}"""
        send(aOut, request)
        val until = System.nanoTime() + 5_000_000_000L
        while (started.isEmpty() && System.nanoTime() < until) Thread.sleep(10)
        assertEquals(listOf("com.b"), started.toList())
        // Started, it has as long as it takes: what waits is not dropped at the deadline.
        Thread.sleep(1_000)
        val b = Socket(InetAddress.getLoopbackAddress(), hub.port)
        val bIn = DataInputStream(b.getInputStream())
        send(DataOutputStream(b.getOutputStream()), """{"type":"hello","from":"com.b"}""")
        assertEquals(message, read(bIn))
        assertEquals(request, read(bIn))
        a.close()
        b.close()
      }
  }

  @Test
  fun `what an app sent that is still held goes nowhere once it leaves`() {
    DataLayerHub().start().use { hub ->
      val a = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val aOut = DataOutputStream(a.getOutputStream())
      send(aOut, """{"type":"hello","from":"com.a"}""")
      while (hub.connected < 1) Thread.sleep(10)
      // The world has connected, but its hello is not read yet.
      val world = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val worldIn = DataInputStream(world.getInputStream())
      while (hub.connected < 2) Thread.sleep(10)
      send(aOut, """{"type":"request","from":"com.a","to":"android","id":1,"op":"post"}""")
      a.close()
      // Its bye comes first; the request it sent before is not delivered after it.
      assertEquals("""{"type":"bye","from":"com.a"}""", readPastHellos(worldIn))
      send(DataOutputStream(world.getOutputStream()), """{"type":"hello","from":"android"}""")
      val c = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val cOut = DataOutputStream(c.getOutputStream())
      send(cOut, """{"type":"hello","from":"com.c"}""")
      val marker = """{"type":"broadcast","from":"com.c","event":"marker","body":{}}"""
      send(cOut, marker)
      assertEquals(marker, readPastHellos(worldIn))
      world.close()
      c.close()
    }
  }

  @Test
  fun `frames for a node that just joined go after what was held for it`() {
    // Slow on the world's hello: its node is known, and what was held for it not yet sent.
    val onFrame: (kotlinx.serialization.json.JsonObject) -> Unit = { frame ->
      if (
        frame["type"]?.jsonPrimitive?.content == "hello" &&
          frame["from"]?.jsonPrimitive?.content == "android"
      ) {
        Thread.sleep(500)
      }
    }
    DataLayerHub(onFrame = onFrame).start().use { hub ->
      val a = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val aOut = DataOutputStream(a.getOutputStream())
      send(aOut, """{"type":"hello","from":"com.a"}""")
      while (hub.connected < 1) Thread.sleep(10)
      val world = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val worldIn = DataInputStream(world.getInputStream())
      while (hub.connected < 2) Thread.sleep(10)
      val first = """{"type":"request","from":"com.a","to":"android","id":1,"op":"serviceStart"}"""
      send(aOut, first)
      Thread.sleep(100) // held: the world's hello is not read yet
      send(DataOutputStream(world.getOutputStream()), """{"type":"hello","from":"android"}""")
      Thread.sleep(200)
      val second = """{"type":"request","from":"com.a","to":"android","id":2,"op":"serviceStop"}"""
      send(aOut, second)
      assertEquals(first, readPastHellos(worldIn))
      assertEquals(second, readPastHellos(worldIn))
      a.close()
      world.close()
    }
  }

  @Test
  fun `a reply to a node that left is not held for the next to join as it`() {
    DataLayerHub().start().use { hub ->
      val world = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val worldOut = DataOutputStream(world.getOutputStream())
      val watcher = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val watcherIn = DataInputStream(watcher.getInputStream())
      send(worldOut, """{"type":"hello","from":"android"}""")
      send(DataOutputStream(watcher.getOutputStream()), """{"type":"hello","from":"com.w"}""")
      while (hub.connected < 2) Thread.sleep(10)
      // The app asked, then left before the answer.
      send(worldOut, """{"type":"reply","from":"android","to":"com.a","id":1,"body":{}}""")
      // The world's frames are handled in order: once the watcher hears the one after, the hub has
      // dealt with the reply, before the app comes back.
      val handled = """{"type":"broadcast","from":"android","event":"handled","body":{}}"""
      send(worldOut, handled)
      assertEquals(handled, readPastHellos(watcherIn))
      val again = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val againIn = DataInputStream(again.getInputStream())
      send(DataOutputStream(again.getOutputStream()), """{"type":"hello","from":"com.a"}""")
      while (hub.connected < 3) Thread.sleep(10)
      val marker = """{"type":"broadcast","from":"android","event":"marker","body":{}}"""
      Thread.sleep(100)
      send(worldOut, marker)
      assertEquals(marker, readPastHellos(againIn))
      world.close()
      watcher.close()
      again.close()
    }
  }

  @Test
  fun `a request to an app the device cannot start goes nowhere`() {
    DataLayerHub(startOnDemand = { false }).start().use { hub ->
      val a = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val aOut = DataOutputStream(a.getOutputStream())
      val c = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val cIn = DataInputStream(c.getInputStream())
      send(aOut, """{"type":"hello","from":"com.a"}""")
      send(DataOutputStream(c.getOutputStream()), """{"type":"hello","from":"com.c"}""")
      while (hub.connected < 2) Thread.sleep(10)
      read(cIn) // a's hello
      send(aOut, """{"type":"request","from":"com.a","to":"com.x","id":1,"op":"ping"}""")
      // Frames from one connection are handled in order: the next c hears is the one after.
      val marker = """{"type":"broadcast","from":"com.a","event":"marker","body":{}}"""
      send(aOut, marker)
      assertEquals(marker, read(cIn))
      a.close()
      c.close()
    }
  }

  @Test
  fun `routes the sim-transport transcript as it says`() {
    // fixtures/wire/sim-transport.jsonl: each frame sent from a connection reaches exactly the
    // connections it names, in order; fixtures/test_wire.py checks it against the schema's rules.
    var dir: java.io.File? = java.io.File("").absoluteFile
    while (dir != null && !java.io.File(dir, "fixtures/wire").isDirectory) dir = dir.parentFile
    val lines = java.io.File(checkNotNull(dir), "fixtures/wire/sim-transport.jsonl").readLines()
    val hubs = LinkedHashMap<String, DataLayerHub>()
    val sockets = LinkedHashMap<String, Socket>()
    try {
      for (line in lines.filter { it.isNotBlank() }) {
        val entry = Json.parseToJsonElement(line).jsonObject
        val note = entry.getValue("note").jsonPrimitive.content
        val hub =
          hubs.getOrPut(entry["hub"]?.jsonPrimitive?.content ?: "bus") { DataLayerHub().start() }
        entry["open"]?.let {
          val socket = Socket(InetAddress.getLoopbackAddress(), hub.port)
          socket.soTimeout = 5_000
          sockets[it.jsonPrimitive.content] = socket
          val count = sockets.count { (name, _) -> name in connectionsOf(lines, entry["hub"]) }
          while (hub.connected < count) Thread.sleep(10)
          return@let
        }
          ?: run {
            val frame = entry.getValue("frame").jsonObject
            entry["from"]?.let {
              send(
                DataOutputStream(sockets.getValue(it.jsonPrimitive.content).getOutputStream()),
                frame.toString(),
              )
            }
            entry["close"]?.let { sockets.remove(it.jsonPrimitive.content)!!.close() }
            for (to in entry.getValue("delivered").jsonArray.map { it.jsonPrimitive.content }) {
              val heard = read(DataInputStream(sockets.getValue(to).getInputStream()))
              assertEquals(frame, Json.parseToJsonElement(heard).jsonObject, "$note: at $to")
            }
          }
      }
      // Nothing reached a connection that the transcript does not name.
      Thread.sleep(200)
      for ((name, socket) in sockets) assertEquals(0, socket.getInputStream().available(), name)
    } finally {
      sockets.values.forEach(Socket::close)
      hubs.values.forEach(DataLayerHub::close)
    }
  }

  /** The connections the transcript [lines] opens on [hub] (null for the device bus's). */
  private fun connectionsOf(
    lines: List<String>,
    hub: kotlinx.serialization.json.JsonElement?,
  ): Set<String> =
    lines
      .filter { it.isNotBlank() }
      .map { Json.parseToJsonElement(it).jsonObject }
      .filter { it["hub"] == hub && it["open"] != null }
      .map { it.getValue("open").jsonPrimitive.content }
      .toSet()

  @Test
  fun `a frame for a node not joined yet waits for its hello, up to the deadline`() {
    DataLayerHub().start().use { hub ->
      hub.helloDeadlineMillis = 500
      val a = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val aOut = DataOutputStream(a.getOutputStream())
      send(aOut, """{"type":"hello","from":"com.a"}""")
      val early = """{"type":"request","from":"com.a","to":"android","id":1,"op":"ping"}"""
      send(aOut, early)
      send(aOut, """{"type":"request","from":"com.a","to":"com.late","id":2,"op":"ping"}""")
      // The world joins in time, and is sent what came for it first.
      val world = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val worldIn = DataInputStream(world.getInputStream())
      send(DataOutputStream(world.getOutputStream()), """{"type":"hello","from":"android"}""")
      assertEquals(early, readPastHellos(worldIn))
      // One that joins past the deadline is sent nothing held for it.
      Thread.sleep(1_000)
      val late = Socket(InetAddress.getLoopbackAddress(), hub.port)
      val lateIn = DataInputStream(late.getInputStream())
      send(DataOutputStream(late.getOutputStream()), """{"type":"hello","from":"com.late"}""")
      val marker = """{"type":"broadcast","from":"com.a","event":"marker","body":{}}"""
      while (hub.connected < 3) Thread.sleep(10)
      Thread.sleep(100)
      send(aOut, marker)
      assertEquals(marker, readPastHellos(lateIn))
      listOf(a, world, late).forEach(Socket::close)
    }
  }

  @Test
  fun `a frame with a to reaches that node's connections alone`() {
    DataLayerHub().start().use { hub ->
      fun join(node: String, pkg: String): Pair<DataOutputStream, DataInputStream> {
        val socket = Socket(InetAddress.getLoopbackAddress(), hub.port)
        val out = DataOutputStream(socket.getOutputStream())
        send(out, """{"type":"hello","from":"$node","package":"$pkg"}""")
        return out to DataInputStream(socket.getInputStream())
      }
      val (phoneOut, phoneIn) = join("phone-sim", "com.a")
      while (hub.connected < 1) Thread.sleep(10)
      // A node of two apps, and another node.
      val (_, watchA) = join("watch-sim", "com.a")
      val (_, watchB) = join("watch-sim", "com.b")
      val (_, tablet) = join("tablet-sim", "com.a")
      while (hub.connected < 4) Thread.sleep(10)
      Thread.sleep(100)
      val message = """{"type":"message","from":"phone-sim","to":"watch-sim","package":"com.a"}"""
      send(phoneOut, message)
      val everyone = """{"type":"capabilities","from":"phone-sim","package":"com.a"}"""
      send(phoneOut, everyone)
      fun next(input: DataInputStream): String {
        // Past the hellos of the nodes that joined after this one.
        while (true) read(input)
          .takeIf { "\"hello\"" !in it }
          ?.let {
            return it
          }
      }
      assertEquals(message, readPastHellos(watchA))
      assertEquals(message, readPastHellos(watchB))
      assertEquals(everyone, readPastHellos(watchA))
      assertEquals(everyone, readPastHellos(tablet))
      phoneIn.close()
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

  @Test
  fun `addListener relays frames across separate Unix sockets and cleans them up on close`() {
    val dir = Files.createTempDirectory("dl-multi-").toFile()
    val sock1 = File(dir, "phone/dl.sock")
    val sock2 = File(dir, "watch/dl.sock")
    try {
      DataLayerHub().startOn(sock1).use { hub ->
        val extra = hub.addListener(sock2)
        assertEquals(sock2.absoluteFile, extra)
        val c1 = SocketChannel.open(UnixDomainSocketAddress.of(sock1.toPath()))
        val c2 = SocketChannel.open(UnixDomainSocketAddress.of(sock2.toPath()))
        val out1 =
          DataOutputStream(ee.schimke.composeai.simulator.launch.sandbox.ChannelStreams.output(c1))
        val in2 =
          DataInputStream(ee.schimke.composeai.simulator.launch.sandbox.ChannelStreams.input(c2))
        val out2 =
          DataOutputStream(ee.schimke.composeai.simulator.launch.sandbox.ChannelStreams.output(c2))
        send(out1, """{"type":"hello","from":"phone"}""")
        send(out2, """{"type":"hello","from":"watch"}""")
        while (hub.connected < 2) Thread.sleep(10)
        val msg = """{"type":"message","from":"phone","to":"watch","path":"/ping"}"""
        send(out1, msg)
        assertEquals(msg, readPastHellos(in2))
        c1.close()
        c2.close()
      }
      assertFalse(sock1.exists(), "primary socket should be deleted on close")
      assertFalse(sock2.exists(), "extra socket should be deleted on close")
    } finally {
      dir.deleteRecursively()
    }
  }
}
