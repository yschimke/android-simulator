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
  /**
   * The ports the app may reach on an allowed host; null for any. A server running other people's
   * apps passes 80 and 443: `CONNECT mail.example.com:25` is a tunnel like any other.
   */
  private val ports: Set<Int>? = null,
) : AutoCloseable {

  /**
   * An HTTP proxy's Unix socket every connection goes out through instead, as `CONNECT host:port`
   * by name (plain `http://` too, tunnelled to port 80): for a host with no network or name
   * resolution of its own, a guest VM whose one link out is this socket. Names are not resolved
   * here, so [blockPrivateNetworks] can only refuse an address literal; that proxy refuses private
   * and local addresses by what the names resolve to. [allow] and [ports] are checked here first.
   * It replaces [proxies]. Set only by the constructor that takes it, so the primary constructor
   * and its default-argument form keep their published signatures.
   */
  private var upstream: File? = null

  /** The proxy as it was before [ports]: kept for binary compatibility. */
  public constructor(
    socket: File,
    allow: Set<String>,
    hostPorts: Set<Int>,
    onBlocked: (String) -> Unit,
    proxies: ProxySelector?,
    blockPrivateNetworks: Boolean,
  ) : this(socket, allow, hostPorts, onBlocked, proxies, blockPrivateNetworks, null)

  /** A proxy whose connections all go out through [upstream]. */
  public constructor(
    socket: File,
    allow: Set<String> = emptySet(),
    hostPorts: Set<Int> = emptySet(),
    onBlocked: (String) -> Unit = {},
    proxies: ProxySelector? = ProxySelector.getDefault(),
    blockPrivateNetworks: Boolean = false,
    ports: Set<Int>? = null,
    upstream: File?,
  ) : this(socket, allow, hostPorts, onBlocked, proxies, blockPrivateNetworks, ports) {
    this.upstream = upstream
  }

  /**
   * Hosts decided while the app runs ([HostApprovals]): a host off [allow] waits for a person's or
   * an agent's answer instead of being refused, and an empty [allow] then lets nothing through
   * unasked. Set only by the constructor that takes it, as [upstream] is.
   */
  public var approvals: HostApprovals? = null
    private set

  /** A proxy that asks [approvals] about each host off [allow]. */
  public constructor(
    socket: File,
    allow: Set<String> = emptySet(),
    hostPorts: Set<Int> = emptySet(),
    onBlocked: (String) -> Unit = {},
    proxies: ProxySelector? = ProxySelector.getDefault(),
    blockPrivateNetworks: Boolean = false,
    ports: Set<Int>? = null,
    upstream: File? = null,
    approvals: HostApprovals?,
  ) : this(socket, allow, hostPorts, onBlocked, proxies, blockPrivateNetworks, ports) {
    this.upstream = upstream
    this.approvals = approvals
  }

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

  /** What came of the hosts asked for once [MAX_HOSTS] had their own entry. */
  private val others = HostStats()

  /**
   * Each host the app asked for, lower case, and what came of it: the first [MAX_HOSTS] of them,
   * since the app chooses the names. The rest are counted together under [OTHER_HOSTS].
   */
  public val hosts: Map<String, HostStats>
    get() =
      if (others.connections + others.refused == 0L) table else table + (OTHER_HOSTS to others)

  private fun statsFor(host: String): HostStats =
    table[host]
      ?: if (table.size >= MAX_HOSTS) others else table.computeIfAbsent(host) { HostStats() }

  /** Connections being served; one past [MAX_CONNECTIONS] is closed as it arrives. */
  private val slots = java.util.concurrent.Semaphore(MAX_CONNECTIONS)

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
        // Each connection is two threads here, and the app chooses how many it opens.
        if (!slots.tryAcquire()) {
          runCatching { client.close() }
          continue
        }
        pool.execute {
          // A request head not sent in time holds a thread for nothing: the connection is closed.
          val headRead = java.util.concurrent.atomic.AtomicBoolean(false)
          val deadline =
            DEADLINES.schedule(
              { if (!headRead.get()) runCatching { client.close() } },
              HEAD_TIMEOUT_MS,
              java.util.concurrent.TimeUnit.MILLISECONDS,
            )
          try {
            runCatching {
              serve(
                ChannelStreams.input(client),
                ChannelStreams.output(client),
                onHead = { headRead.set(true) },
              ) {
                client.shutdownOutput()
              }
            }
          } finally {
            deadline.cancel(false)
            runCatching { client.close() }
            slots.release()
          }
        }
      }
    }
    return this
  }

  internal fun allows(host: String): Boolean {
    // Asking about each host, an empty list is none of them, not all.
    if (allow.isEmpty()) return approvals == null
    val h = host.lowercase().trimEnd('.')
    return allow.any { a -> h == a || h.endsWith(".$a") }
  }

  /**
   * One client connection: a `CONNECT` tunnel, or one plain HTTP request. [endOutput] half-closes
   * the client's side, so a response that ends when the server closes ends for the app too.
   */
  private fun serve(
    input: InputStream,
    output: OutputStream,
    onHead: () -> Unit = {},
    endOutput: () -> Unit,
  ) {
    val head = readHead(input) ?: return
    onHead()
    val lines = head.split("\r\n")
    val requestLine = lines.first()
    if (requestLine.any { it == '\r' || it == '\n' }) {
      return reply(output, 400, "Bad Request")
    }
    val (method, target) = requestLine.split(' ').let { it.getOrNull(0) to it.getOrNull(1) }
    if (method == null || target == null || target.any { it.code <= 0x20 }) {
      return reply(output, 400, "Bad Request")
    }
    val connect = method.equals("CONNECT", ignoreCase = true)
    val uri = if (connect) null else runCatching { URI(target) }.getOrNull()
    val host =
      (if (connect) target.substringBeforeLast(':') else uri?.host)
        ?.removePrefix("[")
        ?.removeSuffix("]")
    val port =
      if (connect) target.substringAfterLast(':').toIntOrNull() ?: 443
      else uri?.port?.takeIf { it > 0 } ?: 80
    if (host == null || !isValidHost(host) || port !in 1..65535) {
      return reply(output, 400, "Bad Request")
    }
    val stats = statsFor(host.lowercase())
    val alias = host == HOST_ALIAS
    val refusal =
      when {
        alias ->
          if (port in hostPorts) null
          else "the host's port $port is not on the app's --allow-host-ports list"
        isLoopback(host) -> LOOPBACK_REFUSAL
        blockPrivateNetworks && isPrivateLiteral(host) -> PRIVATE_REFUSAL
        // The port first: a host the app cannot reach at this port is not worth asking about.
        ports != null && port !in ports -> "port $port is not one the app may reach"
        allows(host) -> null
        approvals == null -> "$host is not on the app's --allow-host list"
        // Asked last, since it may wait: only a host nothing else refuses.
        else -> approvalRefusal(approvals!!, host, port)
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
        runCatching { remote.shutdownOutput() }
      } else {
        // Exactly one request, its body by its own framing, and `Connection: close`: the client's
        // later bytes are never passed on, so a second request on the same connection, for a host
        // the allow list refuses, cannot ride on the first one's check through the host's proxy.
        // An origin server wants the path; a proxy, the absolute form it was given.
        val requestLine =
          if (remote.viaProxy) lines.first()
          else
            "$method ${uri!!.rawPath.ifEmpty { "/" }}${uri.rawQuery?.let { "?$it" } ?: ""} ${lines.first().substringAfterLast(' ')}"
        // The host checked is the host asked: the client's own `Host` could name another site
        // behind the same address (a CDN's), so it is replaced.
        val headers =
          lines.drop(1).filterNot {
            it.startsWith("Proxy-", ignoreCase = true) ||
              it.startsWith("Connection:", ignoreCase = true) ||
              it.startsWith("Keep-Alive:", ignoreCase = true) ||
              it.startsWith("Host:", ignoreCase = true)
          } +
            "Host: ${if (port == 80) authorityHost(host) else authority(host, port)}" +
            "Connection: close"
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

  /**
   * Why [host], off [allow], is refused after asking [approvals] (which may wait for an answer), or
   * null when it was granted.
   */
  private fun approvalRefusal(approvals: HostApprovals, host: String, port: Int): String? =
    when {
      approvals.await(host, port) -> null
      approvals.decisions[host.lowercase().trimEnd('.')]?.state == HostApprovals.State.DENIED ->
        "$host was refused for this session"
      else -> "$host is waiting for approval (the `hosts` command grants it)"
    }

  /** A connection to [host]:[port], through the host's own proxy when it has one. */
  private class Upstream(
    val input: InputStream,
    val output: OutputStream,
    val viaProxy: Boolean,
    private val halfClose: () -> Unit,
    private val closer: AutoCloseable,
  ) : AutoCloseable {
    constructor(
      socket: Socket,
      viaProxy: Boolean,
    ) : this(
      socket.getInputStream(),
      socket.getOutputStream(),
      viaProxy,
      socket::shutdownOutput,
      socket,
    )

    fun shutdownOutput() = halfClose()

    override fun close() = closer.close()
  }

  /**
   * A tunnel to [host]:[port] through [upstream], asked for by name: this host resolves nothing.
   * Its refusal (`403`, a host off its own list or a private address) is a refusal here too.
   */
  private fun viaUpstream(upstream: File, host: String, port: Int): Upstream {
    val channel =
      java.nio.channels.SocketChannel.open(StandardProtocolFamily.UNIX).apply {
        connect(UnixDomainSocketAddress.of(upstream.toPath()))
      }
    try {
      val input = ChannelStreams.input(channel)
      val output = ChannelStreams.output(channel)
      output.write(
        "CONNECT ${authority(host, port)} HTTP/1.1\r\nHost: ${authority(host, port)}\r\n\r\n"
          .toByteArray(),
      )
      output.flush()
      val status = readHead(input)?.lineSequence()?.firstOrNull().orEmpty()
      if (!status.matches(Regex("HTTP/1\\.[01] 200.*"))) {
        channel.close()
        val code = status.split(' ').getOrNull(1)
        throw if (code == "403") Refused("the egress proxy refused $host:$port")
        else IOException("the egress proxy answered: $status")
      }
      return Upstream(input, output, false, { channel.shutdownOutput() }, channel)
    } catch (e: IOException) {
      runCatching { channel.close() }
      throw e
    }
  }

  private fun open(host: String, port: Int, tunnel: Boolean): Upstream {
    // No resolution here: the upstream's host does it, and refuses what it must.
    upstream?.let {
      return viaUpstream(it, host, port)
    }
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
      // This host's own addresses, public ones too: its services, by the address the world uses.
      if (resolved.any(::isLocalInterface)) throw Refused(LOOPBACK_REFUSAL)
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
    internal fun authority(host: String, port: Int): String = "${authorityHost(host)}:$port"

    private fun authorityHost(host: String): String = if (':' in host) "[$host]" else host

    /** The most connections served at once, per proxy (per jail). */
    public const val MAX_CONNECTIONS: Int = 64

    /** How many hosts [hosts] names; the rest are counted under [OTHER_HOSTS]. */
    public const val MAX_HOSTS: Int = 256

    /** [hosts]' entry for the hosts asked for beyond [MAX_HOSTS]. */
    public const val OTHER_HOSTS: String = "(other hosts)"

    /** The longest host name DNS allows. */
    private const val MAX_HOST_LENGTH = 253

    private const val HEAD_TIMEOUT_MS = 30_000L
    private const val MAX_LINE = 8 * 1024

    private val DEADLINES =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "sandbox-proxy-deadlines").apply { isDaemon = true }
      }

    /** Whether [address] is one of this machine's own interfaces' addresses. */
    internal fun isLocalInterface(address: InetAddress): Boolean = runCatching {
      java.net.NetworkInterface.getByInetAddress(address) != null
    }
      .getOrDefault(false)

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

    private val DNS_LABEL = Regex("^[A-Za-z0-9](?:[A-Za-z0-9-]{0,61}[A-Za-z0-9])?$")
    private val IPV6_LITERAL = Regex("^[0-9A-Fa-f:.]+$")

    /**
     * True when [host] is a syntactically valid DNS hostname or IPv4/IPv6 literal with no control
     * characters, whitespace, or header-smuggling bytes.
     */
    internal fun isValidHost(host: String): Boolean {
      if (host.isEmpty() || host.length > MAX_HOST_LENGTH) return false
      if (host.any { it.code <= 0x20 || it.code >= 0x7f }) return false
      if (':' in host) {
        return IPV6_LITERAL.matches(host) && runCatching { InetAddress.getByName(host) }.isSuccess
      }
      val trimmed = host.removeSuffix(".")
      if (trimmed.isEmpty() || trimmed.endsWith('.')) return false
      return trimmed.split('.').all { label -> label.length in 1..63 && DNS_LABEL.matches(label) }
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
        4 ->
          b[0] == 0 ||
            (b[0] == 100 && b[1] in 64..127) ||
            // IETF protocol assignments, benchmarking, the documentation blocks, and 240/4
            // (reserved, with the broadcast address): none is a public host.
            (b[0] == 192 && b[1] == 0 && b[2] in setOf(0, 2)) ||
            (b[0] == 198 && b[1] in 18..19) ||
            (b[0] == 198 && b[1] == 51 && b[2] == 100) ||
            (b[0] == 203 && b[1] == 0 && b[2] == 113) ||
            b[0] >= 240
        16 -> {
          fun embedded(from: Int) =
            isPrivate(InetAddress.getByAddress(address.address.copyOfRange(from, from + 4)))
          (b[0] and 0xFE) == 0xFC ||
            // ::ffff:a.b.c.d, which Java usually unwraps itself, and ::a.b.c.d (IPv4-compatible):
            // checked as the IPv4 they carry.
            (b.subList(0, 10).all { it == 0 } &&
              ((b[10] == 0xFF && b[11] == 0xFF) || (b[10] == 0 && b[11] == 0)) &&
              embedded(12)) ||
            // Translated to IPv4 by a gateway, so an address it carries may be private: NAT64
            // (64:ff9b::/96, 64:ff9b:1::/48), 6to4 (2002::/16), Teredo (2001::/32), and the
            // documentation (2001:db8::/32) and discard (100::/64) prefixes.
            (b[0] == 0x00 && b[1] == 0x64 && b[2] == 0xFF && b[3] == 0x9B) ||
            (b[0] == 0x20 && b[1] == 0x02) ||
            (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x00 && b[3] == 0x00) ||
            (b[0] == 0x20 && b[1] == 0x01 && b[2] == 0x0D && b[3] == 0xB8) ||
            (b[0] == 0x01 && b[1] == 0x00 && b.subList(2, 8).all { it == 0 })
        }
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

    /** A CRLF-terminated line, without it; null at end of input or past [MAX_LINE]. */
    private fun readLine(input: InputStream): String? {
      val bytes = ByteArrayOutputStream()
      while (bytes.size() <= MAX_LINE) {
        val b = input.read()
        if (b < 0) return null
        if (b == '\n'.code) return bytes.toString(Charsets.ISO_8859_1).removeSuffix("\r")
        bytes.write(b)
      }
      return null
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
