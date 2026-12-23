package ee.schimke.composeai.cli.simulator.remote

import com.sun.net.httpserver.HttpServer
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.URLDecoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException

/**
 * What a person answers in their browser, brought back to this command: a page on loopback that the
 * service sends the browser to with a one-time code. The code is worth nothing without [verifier],
 * which never leaves this process until it is redeemed; the service was shown only its [challenge].
 */
internal class BrowserCallback(done: String, failed: String) : AutoCloseable {
  val verifier: String = B64.encodeToString(ByteArray(32).also(SecureRandom()::nextBytes))
  val challenge: String =
    B64.encodeToString(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
  private val code = CompletableFuture<String>()
  private val http =
    HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).also { http ->
      http.createContext("/callback") { exchange ->
        val query =
          exchange.requestURI.rawQuery
            .orEmpty()
            .split('&')
            .mapNotNull { part ->
              val k = part.substringBefore('=', "")
              if (k.isEmpty()) null
              else k to URLDecoder.decode(part.substringAfter('='), Charsets.UTF_8)
            }
            .toMap()
        val got = query["code"]
        val page = if (got != null) done else failed
        val bytes =
          "<!doctype html><meta charset=utf-8><title>android-simulator</title><p>$page</p>"
            .toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.responseHeaders.add("Cache-Control", "no-store")
        exchange.sendResponseHeaders(if (got != null) 200 else 400, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
        if (got != null) code.complete(got)
      }
      http.start()
    }

  val port: Int
    get() = http.address.port

  /** The code, or null when none came back in [minutes]. */
  fun await(minutes: Long = WAIT_MINUTES): String? =
    try {
      code.get(minutes, TimeUnit.MINUTES)
    } catch (_: TimeoutException) {
      null
    }

  override fun close() = http.stop(0)

  companion object {
    const val WAIT_MINUTES = 5L
    private val B64 = Base64.getUrlEncoder().withoutPadding()

    /**
     * What the service's approval page shows for [challenge] too (its
     * `SimulatorAdbApprovals.checkCode`).
     */
    fun checkCode(challenge: String): String =
      MessageDigest.getInstance("SHA-256")
        .digest(challenge.toByteArray(Charsets.US_ASCII))
        .take(4)
        .joinToString("") { "%02X".format(it) }
        .chunked(4)
        .joinToString("-")
  }
}
