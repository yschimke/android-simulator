package ee.schimke.composeai.simulator.launch.sandbox

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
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
public class SandboxProxy(
  public val socket: File,
  /**
   * Hosts the app may reach, exactly or as a suffix after a dot (`example.com` takes
   * `api.example.com`); empty for any.
   */
  private val allow: Set<String> = emptySet(),
  /**
   * The ports of the host's own loopback the app may reach, as the emulator's host alias `10.0.2.2`
   * (`--allow-host-ports`): a local backend or the Firebase emulators. Nothing else on the host's
   * loopback is the app's, under any name.
   */
  private val hostPorts: Set<Int> = emptySet(),
  private val onBlocked: (String) -> Unit = {},
  private val proxies: ProxySelector? = ProxySelector.getDefault(),
  /**
   * Refuse every private, link-local and shared address too, by name or number: the networks a
   * server's other machines and its cloud's metadata service (`169.254.169.254`) are on. A desktop
   * app may want a backend on the user's LAN, so it is off there; a server running other people's
   * apps turns it on.
   */
  private val blockPrivateNetworks: Boolean = false,
) : AutoCloseable {

  /** Per host the app asked for: connections made, and refused. */
  public class HostStats {
    internal val connectionCount = AtomicLong()
    internal val refusedCount = AtomicLong()

    public val connections: Long
      get() = connectionCount.get()

    public val refused: Long
      get() = refusedCount.get()
  }

  private val table = ConcurrentHashMap<String, HostStats>()

  /** Each host the app asked for, lower case, and what came of it. */
  public val hosts: Map<String, HostStats>
    get() = table

  private val server: ServerSocketChannel =
    ServerSocketChannel.open(StandardProtocolFamily.UNIX).apply {
      socket.delete()
      bind(UnixDomainSocketAddress.of(socket.toPath()))
    }
  private val pool: ExecutorService = Executors.newCachedThreadPool { r ->
    Thread(r, "sandbox-proxy").apply { isDaemon = true }
  }

  public fun start(): SandboxProxy {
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

  internal fun allows(host: String): Boolean {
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
    val host =
      (if (connect) target.substringBeforeLast(':') else uri?.host)
        ?.removePrefix("[")
        ?.removeSuffix("]")
    val port =
      if (connect) target.substringAfterLast(':').toIntOrNull() ?: 443
      else uri?.port?.takeIf { it > 0 } ?: 80
    if (host.isNullOrEmpty()) return reply(output, 400, "Bad Request")
    val stats = table.computeIfAbsent(host.lowercase()) { HostStats() }
    val alias = host == HOST_ALIAS
    val refusal =
      when {
        alias ->
          if (port in hostPorts) null
          else "the host's port $port is not on the app's --allow-host-ports list"
        isLoopback(host) -> LOOPBACK_REFUSAL
        blockPrivateNetworks && isPrivateLiteral(host) -> PRIVATE_REFUSAL
        !allows(host) -> "$host is not on the app's --allow-host list"
        else -> null
      }
    if (refusal != null) {
      stats.refusedCount.incrementAndGet()
      onBlocked(host)
      return reply(output, 403, "Forbidden", "android-simulator: $refusal\n")
    }
    val upstream =
      try {
        if (alias) {
          // The host's own loopback, at the port allowed: never through the host's proxy.
          Upstream(
            Socket().apply { connect(InetSocketAddress(LOOPBACK, port), CONNECT_TIMEOUT_MS) },
            false,
          )
        } else open(host, port, tunnel = connect || port == 443 || blockPrivateNetworks)
      } catch (e: Refused) {
        stats.refusedCount.incrementAndGet()
        onBlocked(host)
        return reply(output, 403, "Forbidden", "android-simulator: ${e.message}\n")
      } catch (e: IOException) {
        return reply(output, 502, "Bad Gateway", "android-simulator: $host:$port: ${e.message}\n")
      }
    stats.connectionCount.incrementAndGet()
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
    // A name that resolves to the host's loopback is the host's own services by another name:
    // refused, and the address checked is the one connected to, so the name cannot change between.
    val resolved = runCatching { InetAddress.getAllByName(host).toList() }.getOrNull()
    if (resolved != null && resolved.any { it.isLoopbackAddress || it.isAnyLocalAddress }) {
      throw Refused(LOOPBACK_REFUSAL)
    }
    if (blockPrivateNetworks) {
      // Fail closed: a name this host cannot resolve might resolve, through the host's proxy, to
      // anywhere; and every connection below goes to the address checked here, never the name, so
      // no later lookup can answer differently.
      if (resolved.isNullOrEmpty()) throw Refused("$host does not resolve here")
      if (resolved.any(::isPrivate)) throw Refused(PRIVATE_REFUSAL)
    }
    if (proxy == null) {
      val address = resolved?.firstOrNull() ?: throw java.net.UnknownHostException(host)
      return Upstream(
        Socket().apply { connect(InetSocketAddress(address, port), CONNECT_TIMEOUT_MS) },
        false,
      )
    }
    val address = proxy.address() as InetSocketAddress
    val socket =
      Socket().apply {
        connect(InetSocketAddress(address.hostString, address.port), CONNECT_TIMEOUT_MS)
      }
    if (!tunnel) return Upstream(socket, true)
    // HTTPS through the host's proxy: tunnel there too, and pass the tunnel on. Blocking private
    // networks, every request tunnels, to the address checked above: the host's proxy resolves
    // nothing for it.
    val target = if (blockPrivateNetworks) resolved!!.first().hostAddress else host
    val out = socket.getOutputStream()
    out.write(
      "CONNECT ${authority(target, port)} HTTP/1.1\r\nHost: ${authority(target, port)}\r\n\r\n"
        .toByteArray(),
    )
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

  private class Refused(message: String) : IOException(message)

  public companion object {
    /** The Android emulator's alias for the host's loopback, as apps built for it use. */
    public const val HOST_ALIAS: String = "10.0.2.2"
    private val LOOPBACK: InetAddress = InetAddress.getByAddress(byteArrayOf(127, 0, 0, 1))
    private const val LOOPBACK_REFUSAL =
      "the host's own services are not the app's to reach (with --allow-host-ports, a port is, " +
        "as 10.0.2.2)"

    private const val PRIVATE_REFUSAL =
      "private, link-local and shared networks (this host's neighbours, a cloud's metadata " +
        "service) are not the app's to reach"

    /** `host:port`, with an IPv6 address in brackets again, as an authority must have it. */
    internal fun authority(host: String, port: Int): String =
      if (':' in host) "[$host]:$port" else "$host:$port"

    /** Whether [host] names the host's loopback without a lookup: `localhost`, or an address. */
    internal fun isLoopback(host: String): Boolean {
      val h = host.lowercase().trimEnd('.')
      if (h == "localhost" || h.endsWith(".localhost")) return true
      // Only a literal address: no name is looked up here.
      if (
        !h.all { it.isDigit() || it == '.' || it == ':' || it in 'a'..'f' } ||
          h.none { it == '.' || it == ':' }
      ) {
        return false
      }
      val address = runCatching { InetAddress.getByName(h) }.getOrNull() ?: return false
      return address.isLoopbackAddress || address.isAnyLocalAddress
    }

    /** Whether [host] is a literal address [isPrivate] refuses; no name is looked up here. */
    internal fun isPrivateLiteral(host: String): Boolean {
      val h = host.lowercase().trimEnd('.')
      if (
        !h.all { it.isDigit() || it == '.' || it == ':' || it in 'a'..'f' } ||
          h.none { it == '.' || it == ':' }
      ) {
        return false
      }
      return runCatching { InetAddress.getByName(h) }.getOrNull()?.let(::isPrivate) ?: false
    }

    /**
     * A private (RFC 1918, IPv6 unique-local), link-local (`169.254/16`, `fe80::/10`, where cloud
     * metadata services answer), shared (`100.64/10`, carrier-grade NAT), multicast or unspecified
     * address, or an IPv4 one of those mapped into IPv6.
     */
    internal fun isPrivate(address: InetAddress): Boolean {
      if (
        address.isSiteLocalAddress ||
          address.isLinkLocalAddress ||
          address.isMulticastAddress ||
          address.isAnyLocalAddress ||
          address.isLoopbackAddress
      ) {
        return true
      }
      val b = address.address.map { it.toInt() and 0xFF }
      return when (b.size) {
        4 -> b[0] == 100 && b[1] in 64..127 || b[0] == 0
        16 ->
          (b[0] and 0xFE) == 0xFC ||
            // ::ffff:a.b.c.d, which Java usually unwraps itself; checked as IPv4 when it does not.
            (b.subList(0, 10).all { it == 0 } &&
              b[10] == 0xFF &&
              b[11] == 0xFF &&
              isPrivate(InetAddress.getByAddress(address.address.copyOfRange(12, 16))))
        else -> false
      }
    }

    private const val CONNECT_TIMEOUT_MS = 15_000
    private const val MAX_HEAD = 64 * 1024

    /**
     * The request body after [headers], as its framing bounds it: `Content-Length` bytes, or a
     * chunked body to its last chunk and trailers. Nothing more of [input] is read.
     */
    internal fun copyBody(headers: List<String>, input: InputStream, output: OutputStream) {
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
    internal fun readHead(input: InputStream): String? {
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
