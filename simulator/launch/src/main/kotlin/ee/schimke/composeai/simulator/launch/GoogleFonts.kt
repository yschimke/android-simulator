package ee.schimke.composeai.simulator.launch

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.ProxySelector
import java.net.ServerSocket
import java.net.Socket
import java.net.URI
import java.net.URLEncoder
import java.net.UnixDomainSocketAddress
import java.net.http.HttpClient
import java.net.http.HttpRequest
import java.net.http.HttpResponse
import java.nio.ByteBuffer
import java.nio.channels.SocketChannel
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.time.Duration
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull

/**
 * Google Fonts for simulated apps, kept in [dir] and filled on demand: the fonts Play services'
 * downloadable fonts provider (`com.google.android.gms.fonts`) answers a Compose or View app with,
 * and the files Flutter's `google_fonts` package fetches from `fonts.gstatic.com`.
 *
 * A simulator only reads [dir] ([AppSimulatorHost.fonts]: bound read-only into its jail, and named
 * to it as [PROPERTY]). When it lacks a font it says so with a `font` event, and this, outside the
 * jail, fetches it ([fetch]) and writes it: an app never writes the cache every other app reads. A
 * font is checked before it is kept: a `google_fonts` file against the SHA-256 its URL names, a
 * Play services font for a font file's signature and size. A font that cannot be had is marked
 * missing for a day, so a simulator waiting for it stops waiting and nothing asks again meanwhile.
 *
 * The cache is `play/<family>-<weight>[i].ttf` and `gstatic/<sha256>.ttf`, each with a `.missing`
 * marker beside it in place of a font that isn't there.
 */
public class GoogleFonts(
  public val dir: File,
  private val fetch: Fetch,
  private val log: (String) -> Unit = {},
  private val clock: () -> Long = System::currentTimeMillis,
) {
  /** An HTTPS GET: the body of a 200, null for any other answer. */
  public fun interface Fetch {
    @Throws(IOException::class) public fun get(uri: URI): ByteArray?
  }

  private val pending = ConcurrentHashMap.newKeySet<String>()
  private val worker: ExecutorService by lazy {
    Executors.newSingleThreadExecutor { Thread(it, "google-fonts").apply { isDaemon = true } }
  }

  /**
   * Answers a simulator's `font` event in the background; false when [event] is not one, or asks
   * for nothing this can fetch.
   */
  public fun onEvent(event: JsonObject): Boolean {
    if ((event["event"] as? JsonPrimitive)?.contentOrNull != EVENT) return false
    val request = request(event) ?: return false
    if (!pending.add(request.key)) return true
    worker.execute {
      try {
        fill(request)
      } finally {
        pending.remove(request.key)
      }
    }
    return true
  }

  /** Fetches and keeps what [request] asks for, unless it is already kept or known missing. */
  internal fun fill(request: Request) {
    val file = File(dir, request.key)
    val missing = File(dir, request.key + MISSING)
    if (file.isFile) {
      if (request is Request.Gstatic) name(request)
      return
    }
    if (missing.isFile && clock() - missing.lastModified() < MISSING_FOR_MILLIS) return
    val bytes =
      try {
        when (request) {
          is Request.Gstatic -> gstatic(request)
          is Request.Play -> play(request)
        }
      } catch (e: IOException) {
        // Offline, or refused by the egress proxy: not known missing, so asked again next time.
        log("google fonts: ${request.key}: ${e.message}")
        return
      }
    file.parentFile.mkdirs()
    if (bytes == null) {
      log("google fonts: ${request.key}: not found")
      missing.writeText("")
      missing.setLastModified(clock())
      return
    }
    val tmp = File.createTempFile(".font", ".tmp", file.parentFile)
    try {
      tmp.writeBytes(bytes)
      Files.move(tmp.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE)
      missing.delete()
      log("google fonts: kept ${request.key} (${bytes.size} bytes)")
    } finally {
      tmp.delete()
    }
    if (request is Request.Gstatic) name(request)
  }

  /**
   * Keeps a `google_fonts` file's cache name beside it, once: what a Flutter app's simulator puts
   * it in the app's files directory under before the app starts.
   */
  private fun name(request: Request.Gstatic) {
    val name = request.name ?: return
    val target = File(dir, "gstatic/${request.sha256}.name")
    if (target.isFile) return
    val tmp = File.createTempFile(".name", ".tmp", target.parentFile)
    try {
      tmp.writeText(name)
      Files.move(tmp.toPath(), target.toPath(), StandardCopyOption.ATOMIC_MOVE)
    } finally {
      tmp.delete()
    }
  }

  private fun gstatic(request: Request.Gstatic): ByteArray? {
    val bytes = fetch.get(URI("https://$GSTATIC/s/a/${request.sha256}.ttf")) ?: return null
    if (bytes.size > MAX_BYTES || sha256(bytes) != request.sha256) {
      log("google fonts: ${request.key}: does not match its SHA-256")
      return null
    }
    return bytes
  }

  private fun play(request: Request.Play): ByteArray? {
    val family = URLEncoder.encode(request.family, Charsets.UTF_8)
    val css =
      fetch.get(
        URI(
          "https://$API/css2?family=$family:ital,wght@${if (request.italic) 1 else 0}," +
            "${request.weight}",
        ),
      ) ?: return null
    val url =
      TTF_URL.find(css.toString(Charsets.UTF_8))?.groupValues?.get(1)?.let(::URI) ?: return null
    if (url.scheme != "https" || url.host != GSTATIC) return null
    val bytes = fetch.get(url) ?: return null
    return bytes.takeIf { it.size <= MAX_BYTES && isFont(it) }
  }

  /** What one `font` event asks for, and where its answer is kept, relative to [dir]. */
  internal sealed class Request(val key: String) {
    /** With [name], its `google_fonts` cache name (`Lobster_regular`), kept beside it. */
    class Gstatic(val sha256: String, val name: String? = null) : Request("gstatic/$sha256.ttf")

    class Play(val family: String, val weight: Int, val italic: Boolean) :
      Request("play/${playName(family, weight, italic)}.ttf")
  }

  public companion object {
    /** The system property naming the cache to a simulator. */
    public const val PROPERTY: String = "composeai.simulator.fonts.dir"

    /** The event a simulator sends for a font it lacks. */
    public const val EVENT: String = "font"

    internal const val MISSING = ".missing"
    internal const val MISSING_FOR_MILLIS = 24L * 60 * 60 * 1000
    internal const val MAX_BYTES = 16 * 1024 * 1024
    internal const val GSTATIC = "fonts.gstatic.com"
    internal const val API = "fonts.googleapis.com"

    /** The hosts a fill reaches: an egress proxy's list must name both. */
    public val HOSTS: Set<String> = setOf(API, GSTATIC)

    private val SHA256 = Regex("[0-9a-f]{64}")
    private val NAME = Regex("[A-Za-z0-9][A-Za-z0-9 -]{0,63}_(regular|italic|[1-9]00(italic)?)")
    private val FAMILY = Regex("[A-Za-z0-9][A-Za-z0-9 ]{0,63}")
    private val TTF_URL = Regex("""url\((https://[^)\s]+\.ttf)\)\s*format\('truetype'\)""")

    /** [family] at [weight], maybe [italic], as the simulator names it in the cache. */
    public fun playName(family: String, weight: Int, italic: Boolean): String =
      family.lowercase().replace(' ', '-') + "-$weight" + if (italic) "i" else ""

    internal fun request(event: JsonObject): Request? {
      fun string(key: String) = (event[key] as? JsonPrimitive)?.contentOrNull
      return when (string("source")) {
        "gstatic" ->
          string("sha256")?.takeIf(SHA256::matches)?.let {
            Request.Gstatic(it, string("name")?.takeIf(NAME::matches))
          }
        "play" -> {
          val family = string("family")?.takeIf(FAMILY::matches) ?: return null
          val weight = (event["weight"] as? JsonPrimitive)?.intOrNull ?: 400
          if (weight !in 1..1000) return null
          val italic = (event["italic"] as? JsonPrimitive)?.booleanOrNull ?: false
          Request.Play(family, weight, italic)
        }
        else -> null
      }
    }

    /** A TrueType or OpenType font, or a collection of them, by its first four bytes. */
    internal fun isFont(bytes: ByteArray): Boolean {
      if (bytes.size < 12) return false
      val tag = bytes.copyOfRange(0, 4)
      return tag.contentEquals(byteArrayOf(0, 1, 0, 0)) ||
        listOf("OTTO", "true", "ttcf").any { tag.contentEquals(it.toByteArray()) }
    }

    internal fun sha256(bytes: ByteArray): String =
      MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    /**
     * Fetches over HTTPS: directly (through this JVM's own proxy settings), or with [proxySocket]
     * through an HTTP proxy's Unix socket, by `CONNECT` (a runner whose only way out is its host's
     * egress proxy).
     */
    public fun https(proxySocket: File? = null): Fetch {
      val builder =
        HttpClient.newBuilder()
          .connectTimeout(Duration.ofSeconds(10))
          .followRedirects(HttpClient.Redirect.NEVER)
      proxySocket?.let { builder.proxy(ProxySelector.of(UnixSocketBridge(it).start())) }
      val client = builder.build()
      return Fetch { uri ->
        require(uri.scheme == "https" && uri.host in HOSTS) { "not a Google Fonts URL: $uri" }
        val response =
          try {
            client.send(
              HttpRequest.newBuilder(uri)
                .timeout(Duration.ofSeconds(30))
                .header("User-Agent", "android-simulator")
                .build(),
              HttpResponse.BodyHandlers.ofByteArray(),
            )
          } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            throw IOException(e)
          }
        response.body().takeIf { response.statusCode() == 200 }
      }
    }
  }

  /**
   * A loopback TCP port that carries each connection on to [socket]: how an HTTP client that knows
   * only TCP proxies reaches a proxy on a Unix socket.
   */
  private class UnixSocketBridge(private val socket: File) {
    fun start(): InetSocketAddress {
      val server = ServerSocket(0, 16, InetAddress.getLoopbackAddress())
      Thread(
          {
            while (!server.isClosed) {
              val client = runCatching { server.accept() }.getOrNull() ?: break
              Thread({ carry(client) }, "google-fonts-bridge").apply { isDaemon = true }.start()
            }
          },
          "google-fonts-bridge-accept",
        )
        .apply { isDaemon = true }
        .start()
      return InetSocketAddress(InetAddress.getLoopbackAddress(), server.localPort)
    }

    private fun carry(client: Socket) {
      client.use {
        val channel =
          runCatching { SocketChannel.open(UnixDomainSocketAddress.of(socket.toPath())) }
            .getOrNull() ?: return
        channel.use {
          // Plain buffers each way: a channel's streams share one lock, and would deadlock here.
          val up =
            Thread(
                {
                  runCatching {
                    val input = client.getInputStream()
                    val buffer = ByteArray(16 * 1024)
                    while (true) {
                      val n = input.read(buffer)
                      if (n < 0) break
                      val out = ByteBuffer.wrap(buffer, 0, n)
                      while (out.hasRemaining()) channel.write(out)
                    }
                  }
                  runCatching { channel.shutdownOutput() }
                },
                "google-fonts-bridge-up",
              )
              .apply { isDaemon = true }
          up.start()
          runCatching {
            val output = client.getOutputStream()
            val buffer = ByteBuffer.allocate(16 * 1024)
            while (channel.read(buffer) >= 0) {
              output.write(buffer.array(), 0, buffer.position())
              buffer.clear()
            }
          }
          runCatching { client.shutdownOutput() }
          up.join()
        }
      }
    }
  }
}
