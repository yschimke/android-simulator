package ee.schimke.composeai.cli.simulator

import ee.schimke.composeai.simulator.launch.SimulatorJvm
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import kotlin.concurrent.thread

/**
 * The way out of a service session's jail, for the app that another engine runs in it. The jail has
 * a loopback interface of its own and no route out; the service's filtering proxy listens on a Unix
 * socket there ([SimulatorJvm.PROPERTY_PROXY_SOCKET]) and decides which hosts the app reaches. JVM
 * and Android HTTP clients take only a port, so this listens on one in the jail and passes each
 * connection to that socket, unread. The simulator's own `ProxyRelay` does the same in its JVM.
 *
 * It takes nothing of an engine but system properties for its app, which each has: aglose's apksim
 * `--jvm`, Google's `DROIDSIM_VM_OPTIONS`. What opens a socket itself, or looks a name up, still
 * finds no network, and so does a WebView's page.
 */
internal object JailProxy {
  /** The port that leads to the jail's proxy, or null without one. */
  fun start(socket: String? = System.getProperty(SimulatorJvm.PROPERTY_PROXY_SOCKET)): Int? {
    if (socket.isNullOrEmpty()) return null
    val proxy = UnixDomainSocketAddress.of(socket)
    // IPv4's loopback, which [properties] names.
    val server = ServerSocket(0, 50, LOOPBACK)
    thread(isDaemon = true, name = "jail-proxy") {
      while (true) {
        val client =
          try {
            server.accept()
          } catch (_: IOException) {
            break
          }
        thread(isDaemon = true, name = "jail-proxy-connection") { relay(client, proxy) }
      }
    }
    return server.localPort
  }

  /** The system properties that send an app's HTTP and HTTPS through [port]; none without one. */
  fun properties(port: Int?): List<String> {
    if (port == null) return emptyList()
    return listOf("http", "https").flatMap {
      listOf("-D$it.proxyHost=${LOOPBACK.hostAddress}", "-D$it.proxyPort=$port")
    } +
      // An app's server for itself stays in the jail.
      "-Dhttp.nonProxyHosts=localhost|127.*|[::1]|0.0.0.0"
  }

  private fun relay(client: Socket, proxy: UnixDomainSocketAddress) {
    try {
      client.use {
        SocketChannel.open(StandardProtocolFamily.UNIX).use { out ->
          out.connect(proxy)
          val down =
            thread(isDaemon = true, name = "jail-proxy-down") {
              try {
                // Not Channels' streams: theirs share a lock, and a waiting read blocks a write.
                val buffer = ByteBuffer.allocate(BUFFER)
                while (out.read(buffer) >= 0) {
                  client.getOutputStream().write(buffer.array(), 0, buffer.position())
                  buffer.clear()
                }
              } catch (_: IOException) {
                // Either side closed.
              } finally {
                runCatching { client.shutdownOutput() }
              }
            }
          val bytes = ByteArray(BUFFER)
          try {
            while (true) {
              val n = client.getInputStream().read(bytes)
              if (n < 0) break
              val buffer = ByteBuffer.wrap(bytes, 0, n)
              while (buffer.hasRemaining()) out.write(buffer)
            }
            out.shutdownOutput()
          } catch (_: IOException) {
            // The app gave up, or the proxy refused: neither has more to say.
            runCatching { out.close() }
          }
          down.join()
        }
      }
    } catch (_: IOException) {
      // The proxy is gone with its session; the app sees a closed connection.
    }
  }

  private const val BUFFER = 16 * 1024
  private val LOOPBACK = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
}
