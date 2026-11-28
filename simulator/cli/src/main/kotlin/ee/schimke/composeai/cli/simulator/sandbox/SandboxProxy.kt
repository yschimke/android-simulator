package ee.schimke.composeai.cli.simulator.sandbox

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Proxy
import java.net.ProxySelector
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.URI
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong

/**
 * The sandboxed app's only way out: an HTTP proxy on a Unix socket ([socket]) that the sandbox
 * binds in, where the simulator's own relay (`:simulator-host`'s `ProxyRelay`) points the app's
 * `http.proxyHost` and `https.proxyHost`. It takes `CONNECT host:port` (HTTPS, and any TLS) and
 * plain `http://` requests; with an [allow] list it refuses every other host, and either way it
 * records each host the app reached ([hosts]), and each it was refused.
 *
 * Its own connections go out as this process's do: through the host's proxy when the JVM has one
 * (`https.proxyHost`, a corporate proxy), else directly.
 */
internal class SandboxProxy(
  val socket: File,
  /**
   * Hosts the app may reach, exactly or as a suffix after a dot (`example.com` takes
   * `api.example.com`); empty for any.
   */
  private val allow: Set<String> = emptySet(),
  private val onBlocked: (String) -> Unit = {},
  private val proxies: ProxySelector? = ProxySelector.getDefault(),
) : AutoCloseable {

  /** Per host the app asked for: connections made, and refused. */
  class HostStats {
    val connections = AtomicLong()
    val refused = AtomicLong()
  }

  val hosts = ConcurrentHashMap<String, HostStats>()

  private val server: ServerSocketChannel =
    ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
      socket.delete()
      bind(UnixDomainSocketAddress.of(socket.toPath()))
    }
  private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
    Thread(r, "sandbox-proxy").apply { isDaemon = true }
  }

  fun start(): SandboxProxy {
    pool.execute {
      while (server.isOpen) {
        val client = runCatching { server.accept() }.getOrNull() ?: break
        pool.execute {
          runCatching {
            serve(ChannelStreams.input(client), ChannelStreams.output(client)) {
              client.shutdownOutput()
            }
          }
          runCatching { client.close() }
        }
      }
    }
    return this
  }

  fun allows(host: String): Boolean {
    if (allow.isEmpty()) return true
    val h = host.lowercase().trimEnd('.')
    return allow.any { a -> h == a || h.endsWith(".$a") }
  }

  /**
   * One client connection: a `CONNECT` tunnel, or one plain HTTP request. [endOutput] half-closes
   * the client's side, so a response that ends when the server closes ends for the app too.
   */
  private fun serve(input: InputStream, output: OutputStream, endOutput: () -> Unit) {
    val head = readHead(input) ?: return
    val lines = head.split("\r\n")
    val (method, target) = lines.first().split(' ').let { it.getOrNull(0) to it.getOrNull(1) }
    if (method == null || target == null) return reply(output, 400, "Bad Request")
    val connect = method.equals("CONNECT", ignoreCase = true)
    val uri = if (connect) null else runCatching { URI(target) }.getOrNull()
    val host = if (connect) target.substringBeforeLast(':') else uri?.host
    val port =
      if (connect) target.substringAfterLast(':').toIntOrNull() ?: 443
      else uri?.port?.takeIf { it > 0 } ?: 80
    if (host.isNullOrEmpty()) return reply(output, 400, "Bad Request")
    val stats = hosts.computeIfAbsent(host.lowercase()) { HostStats() }
    if (!allows(host)) {
      stats.refused.incrementAndGet()
      onBlocked(host)
      return reply(
        output,
        403,
        "Forbidden",
        "android-simulator: $host is not on the app's --allow-host list\n",
      )
    }
    stats.connections.incrementAndGet()
    val upstream =
      try {
        open(host, port, tunnel = connect || port == 443)
      } catch (e: IOException) {
        return reply(output, 502, "Bad Gateway", "android-simulator: $host:$port: ${e.message}\n")
      }
    upstream.use { remote ->
      if (connect) {
        output.write("HTTP/1.1 200 Connection Established\r\n\r\n".toByteArray())
        output.flush()
      }
      val back =
        Thread(
          {
            runCatching { remote.input.copyTo(output) }
            runCatching { output.flush() }
            runCatching { endOutput() }
          },
          "sandbox-proxy-down",
        )
      back.isDaemon = true
      if (connect) {
        back.start()
        runCatching { input.copyTo(remote.output) }
        runCatching { remote.socket.shutdownOutput() }
      } else {
        // Exactly one request, its body by its own framing, and `Connection: close`: the client's
        // later bytes are never passed on, so a second request on the same connection, for a host
        // the allow list refuses, cannot ride on the first one's check through the host's proxy.
        // An origin server wants the path; a proxy, the absolute form it was given.
        val requestLine =
          if (remote.viaProxy) lines.first()
          else
            "$method ${uri!!.rawPath.ifEmpty { "/" }}${uri.rawQuery?.let { "?$it" } ?: ""} ${lines.first().substringAfterLast(' ')}"
        val headers =
          lines.drop(1).filterNot {
            it.startsWith("Proxy-", ignoreCase = true) ||
              it.startsWith("Connection:", ignoreCase = true) ||
              it.startsWith("Keep-Alive:", ignoreCase = true)
          } + "Connection: close"
        remote.output.write((listOf(requestLine) + headers).joinToString("\r\n").toByteArray())
        remote.output.write("\r\n\r\n".toByteArray())
        back.start()
        copyBody(headers, input, remote.output)
        remote.output.flush()
        back.join()
        // Whatever else the client sent (a pipelined request) is read and dropped until it closes,
        // as `Connection: close` asks it to: closing with it unread would reset the connection,
        // and the client could lose the response it had not yet read.
        runCatching { input.copyTo(OutputStream.nullOutputStream()) }
      }
      back.join()
    }
  }

  /** A connection to [host]:[port], through the host's own proxy when it has one. */
  private class Upstream(val socket: Socket, val viaProxy: Boolean) : AutoCloseable {
    val input: InputStream = socket.getInputStream()
    val output: OutputStream = socket.getOutputStream()

    override fun close() = socket.close()
  }

  private fun open(host: String, port: Int, tunnel: Boolean): Upstream {
    val proxy =
      proxies
        ?.select(URI(if (tunnel) "https" else "http", null, host, port, null, null, null))
        ?.firstOrNull { it.type() == Proxy.Type.HTTP }
    if (proxy == null) {
      return Upstream(
        Socket().apply { connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS) },
        false,
      )
    }
    val address = proxy.address() as InetSocketAddress
    val socket =
      Socket().apply {
        connect(InetSocketAddress(address.hostString, address.port), CONNECT_TIMEOUT_MS)
      }
    if (!tunnel) return Upstream(socket, true)
    // HTTPS through the host's proxy: tunnel there too, and pass the tunnel on.
    val out = socket.getOutputStream()
    out.write("CONNECT $host:$port HTTP/1.1\r\nHost: $host:$port\r\n\r\n".toByteArray())
    out.flush()
    val status = readHead(socket.getInputStream())?.lineSequence()?.firstOrNull().orEmpty()
    if (!status.matches(Regex("HTTP/1\\.[01] 200.*"))) {
      socket.close()
      throw IOException("the host's proxy refused: $status")
    }
    return Upstream(socket, false)
  }

  override fun close() {
    runCatching { server.close() }
    pool.shutdownNow()
    socket.delete()
  }

  companion object {
    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val MAX_HEAD = 64 * 1024

    /**
     * The request body after [headers], as its framing bounds it: `Content-Length` bytes, or a
     * chunked body to its last chunk and trailers. Nothing more of [input] is read.
     */
    fun copyBody(headers: List<String>, input: InputStream, output: OutputStream) {
      fun header(name: String) =
        headers
          .firstOrNull { it.startsWith("$name:", ignoreCase = true) }
          ?.substringAfter(':')
          ?.trim()
      if (header("Transfer-Encoding")?.contains("chunked", ignoreCase = true) == true) {
        while (true) {
          val sizeLine = readLine(input) ?: return
          output.write("$sizeLine\r\n".toByteArray())
          val size = sizeLine.substringBefore(';').trim().toLongOrNull(16) ?: return
          if (size == 0L) {
            // Trailers, to the blank line.
            while (true) {
              val trailer = readLine(input) ?: return
              output.write("$trailer\r\n".toByteArray())
              if (trailer.isEmpty()) return
            }
          }
          copyExactly(input, output, size + 2) // the chunk and its CRLF
        }
      }
      header("Content-Length")?.toLongOrNull()?.let { copyExactly(input, output, it) }
    }

    private fun copyExactly(input: InputStream, output: OutputStream, count: Long) {
      val buffer = ByteArray(8192)
      var left = count
      while (left > 0) {
        val n = input.read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
        if (n < 0) return
        output.write(buffer, 0, n)
        left -= n
      }
    }

    /** A CRLF-terminated line, without it; null at end of input. */
    private fun readLine(input: InputStream): String? {
      val bytes = ByteArrayOutputStream()
      while (true) {
        val b = input.read()
        if (b < 0) return null
        if (b == '\n'.code) return bytes.toString(Charsets.ISO_8859_1).removeSuffix("\r")
        bytes.write(b)
      }
    }

    /** An HTTP message's head, up to the blank line, without it; null at end of input. */
    fun readHead(input: InputStream): String? {
      val bytes = ByteArrayOutputStream()
      var matched = 0
      while (bytes.size() < MAX_HEAD) {
        val b = input.read()
        if (b < 0) return null
        bytes.write(b)
        matched = if (b == "\r\n\r\n"[matched].code) matched + 1 else if (b == '\r'.code) 1 else 0
        if (matched == 4) return bytes.toString(Charsets.ISO_8859_1).dropLast(4)
      }
      return null
    }

    private fun reply(output: OutputStream, code: Int, reason: String, body: String = "") {
      output.write(
        "HTTP/1.1 $code $reason\r\nContent-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
          .toByteArray(),
      )
      output.flush()
    }
  }
}
