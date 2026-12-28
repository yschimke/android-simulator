package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import java.io.File
import java.net.HttpURLConnection
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.ServerSocketChannel
import kotlin.concurrent.thread
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

val JailProxyTest by testSuite {
  test("without the jail's proxy the app is told of none") {
    assertNull(JailProxy.start(null))
    assertNull(JailProxy.start(""))
    assertEquals(emptyList(), JailProxy.properties(null))
  }

  test("the app's HTTP goes to the jail's proxy, and its own loopback does not") {
    val properties = JailProxy.properties(4321)
    for (scheme in listOf("http", "https")) {
      assertTrue("-D$scheme.proxyHost=127.0.0.1" in properties)
      assertTrue("-D$scheme.proxyPort=4321" in properties)
    }
    assertTrue(properties.none { ' ' in it }, "an engine takes them on one line")
    assertTrue(properties.single { "nonProxyHosts" in it }.contains("localhost"))
  }

  test("a request and its answer cross, and so does more than either's buffer") {
    unixServer({ server ->
      server.accept().use { peer ->
        val asked = Channels.newInputStream(peer).bufferedReader().readLine()
        val body = "x".repeat(100_000)
        val answer =
          "HTTP/1.1 200 OK\r\nContent-Length: ${body.length}\r\nAsked: $asked\r\n\r\n$body"
        val bytes = ByteBuffer.wrap(answer.toByteArray())
        while (bytes.hasRemaining()) peer.write(bytes)
      }
    }) { port ->
      val proxy = Proxy(Proxy.Type.HTTP, InetSocketAddress(LOOPBACK, port))
      val c = URI("http://example.com/a").toURL().openConnection(proxy) as HttpURLConnection
      c.connectTimeout = 5_000
      c.readTimeout = 5_000
      assertEquals(100_000, c.inputStream.use { it.readBytes() }.size)
      // By name: the jail resolves none.
      assertEquals("GET http://example.com/a HTTP/1.1", c.getHeaderField("Asked"))
    }
  }

  test("what the proxy closes is closed to the app") {
    unixServer({ it.accept().close() }) { port ->
      Socket(LOOPBACK, port).use {
        it.soTimeout = 5_000
        assertEquals(-1, it.getInputStream().read())
      }
    }
  }
}

private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))

private fun unixServer(serve: (ServerSocketChannel) -> Unit, use: (Int) -> Unit) {
  val socket = File.createTempFile("proxy", ".sock").apply { delete() }
  try {
    ServerSocketChannel.open(StandardProtocolFamily.UNIX).use { server ->
      server.bind(UnixDomainSocketAddress.of(socket.path))
      thread(isDaemon = true) { serve(server) }
      use(JailProxy.start(socket.path)!!)
    }
  } finally {
    socket.delete()
  }
}
