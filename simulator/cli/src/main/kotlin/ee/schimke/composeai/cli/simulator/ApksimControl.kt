package ee.schimke.composeai.cli.simulator

import java.io.ByteArrayOutputStream
import java.io.Closeable
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.Channels
import java.nio.channels.SocketChannel
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonPrimitive

/**
 * A client of the control socket that a running apksim engine serves at
 * `~/.apksim/run/<instance>/control.sock`, the one `android apksim ctl|input|screenshot|am|...`
 * itself talks to: a command per line, answered with `OK <length>` and that many bytes, or with one
 * `ERR <message>` line. One connection carries any number of commands. A command costs the engine 1
 * to 150 ms here, where each `android apksim` call starts a launcher (about 0.6 s).
 *
 * The protocol is undocumented (read from the CLI's own traffic), so [ApksimBridge] falls back to
 * the CLI whenever the socket is missing or a command cannot be sent.
 */
internal class ApksimControl(val socket: File) : Closeable {
  /** apksim's answer: [ok] with its [payload], or not, with apksim's [error] line. */
  class Reply(val ok: Boolean, val payload: ByteArray, val error: String)

  /** The command never reached apksim, so it is safe to send another way. */
  class NotSent(message: String, cause: Throwable? = null) : IOException(message, cause)

  /** apksim took the command but did not answer within the timeout. */
  class TimedOut(message: String) : IOException(message)

  private var channel: SocketChannel? = null
  private var input: InputStream? = null

  /** Whether the engine has created its socket (it goes when the instance's engine ends). */
  fun available(): Boolean = socket.exists()

  /** Sends [line] and reads its reply, (re)connecting first if needed. */
  @Synchronized
  fun send(line: String, timeoutMs: Long): Reply {
    require('\n' !in line && '\r' !in line) { "a control command is one line" }
    val ch =
      channel
        ?: try {
          SocketChannel.open(StandardProtocolFamily.UNIX).also {
            it.connect(UnixDomainSocketAddress.of(socket.toPath()))
            channel = it
            input = Channels.newInputStream(it).buffered()
          }
        } catch (e: IOException) {
          throw NotSent("cannot connect to ${socket.path}: ${e.message}", e)
        }
    val expired = AtomicBoolean()
    val timer =
      TIMER.schedule(
        {
          expired.set(true)
          runCatching { ch.close() }
        },
        timeoutMs,
        TimeUnit.MILLISECONDS,
      )
    try {
      try {
        val buffer = ByteBuffer.wrap("$line\n".toByteArray(Charsets.UTF_8))
        while (buffer.hasRemaining()) ch.write(buffer)
      } catch (e: IOException) {
        throw NotSent("cannot write to ${socket.path}: ${e.message}", e)
      }
      val stream = input!!
      val head = readLine(stream) ?: throw EOFException("apksim closed its control socket")
      return when {
        head.startsWith("OK ") -> {
          val length =
            head.removePrefix("OK ").trim().toIntOrNull()
              ?: throw IOException("unexpected reply from apksim: $head")
          val payload = stream.readNBytes(length)
          if (payload.size < length) throw EOFException("apksim closed its control socket")
          Reply(true, payload, "")
        }
        head.startsWith("ERR") -> Reply(false, ByteArray(0), head.removePrefix("ERR").trim())
        else -> throw IOException("unexpected reply from apksim: $head")
      }
    } catch (e: IOException) {
      close()
      if (expired.get() && e !is NotSent) {
        throw TimedOut("apksim did not answer `${line.take(60)}` in ${timeoutMs / 1000}s")
      }
      throw e
    } finally {
      timer.cancel(false)
    }
  }

  @Synchronized
  override fun close() {
    runCatching { channel?.close() }
    channel = null
    input = null
  }

  companion object {
    private val TIMER = Executors.newSingleThreadScheduledExecutor { r ->
      Thread(r, "apksim-control-timeout").apply { isDaemon = true }
    }

    /** The engine's socket for [instance]. */
    fun socketOf(instance: String): File =
      File(System.getProperty("user.home"), ".apksim/run/$instance/control.sock")

    /**
     * The control-socket line for `android apksim input ARGS`: as the CLI writes it, `text` is a
     * JSON string; every other argument is a bare word. Null when an argument cannot be written so
     * (it would be split), leaving the call to the CLI.
     */
    fun inputLine(args: List<String>): String? {
      if (args.firstOrNull() == "text" && args.size == 2) {
        return "input text " + JsonPrimitive(args[1]).toString()
      }
      if (args.any { it.isEmpty() || it.any { c -> c.isWhitespace() || c == '"' } }) return null
      return "input " + args.joinToString(" ")
    }

    /** The control-socket line for `android apksim am ARGS`: the arguments as a JSON array. */
    fun amLine(args: List<String>): String = "am " + JsonArray(args.map { JsonPrimitive(it) })

    private fun readLine(stream: InputStream): String? {
      val bytes = ByteArrayOutputStream()
      while (true) {
        val b = stream.read()
        if (b < 0) return if (bytes.size() == 0) null else bytes.toString(Charsets.UTF_8)
        if (b == '\n'.code) return bytes.toString(Charsets.UTF_8)
        bytes.write(b)
      }
    }
  }
}
