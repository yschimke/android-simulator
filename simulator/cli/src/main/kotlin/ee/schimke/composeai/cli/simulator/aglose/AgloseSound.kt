package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * apksim's `audiowatch`, `micwatch`, `rfcommwatch` and `netwatch`: a connection each, on which what
 * the app plays, that it records, or what it does on its Bluetooth sockets and the network, is a
 * line. The client we are built with has no call for them, so this makes the connections itself.
 */
internal class AgloseSound {
  /** The client's own folder for the launch, which has the control channel's token. */
  @Volatile lateinit var folder: File
  private val port = CompletableFuture<Int>()

  /** A line that the launch printed. */
  fun heard(line: String) {
    if (!port.isDone) PORT.matchEntire(line)?.let { port.complete(it.groupValues[1].toInt()) }
  }

  fun open(heard: (AgloseMixer.Chunk) -> Unit): AutoCloseable =
    connect("audiowatch") { line -> AgloseAudio.chunk(line)?.let(heard) }

  /** apksim's `micwatch`: what it says of recording, and the samples that it takes. */
  fun microphone(recording: (Boolean) -> Unit): AgloseMicrophone.Line {
    val socket =
      connect("micwatch") { line ->
        when (line) {
          "mic recording" -> recording(true)
          "mic idle" -> recording(false)
          else -> System.err.println("aglose-bridge: microphone: $line")
        }
      }
    val out = socket.getOutputStream()
    return object : AgloseMicrophone.Line {
      override fun send(rate: Int, pcm: ByteArray) =
        out.write("pcm $rate ${Base64.getEncoder().encodeToString(pcm)}\n".toByteArray())

      override fun end() = out.write("end\n".toByteArray())

      override fun close() = socket.close()
    }
  }

  /** apksim's `rfcommwatch`: what the app does on its serial Bluetooth sockets. */
  fun rfcomm(heard: (String) -> Unit): AutoCloseable = connect("rfcommwatch", heard)

  /** apksim's `netwatch`: what the app sent and received. */
  fun exchanges(heard: (String) -> Unit): AutoCloseable = connect("netwatch", heard)

  /**
   * A connection of its own that becomes [feed]; [each] gets its lines on a thread, until closed.
   */
  private fun connect(feed: String, each: (String) -> Unit): Socket {
    val socket =
      Socket(InetAddress.getLoopbackAddress(), port.get(ANSWER_MS.toLong(), TimeUnit.MILLISECONDS))
    try {
      val lines = socket.getInputStream().bufferedReader()
      socket.soTimeout = ANSWER_MS
      val token = File(folder, "token").readText().trim()
      socket.getOutputStream().write("auth $token\n$feed\n".toByteArray())
      if (lines.readLine() != "ok") throw IOException("apksim refused its own token")
      val answer = lines.readLine()
      if (answer != "ok $feed") throw AgloseCommandFailed("apksim: $answer")
      socket.soTimeout = 0
      thread(isDaemon = true, name = "aglose-$feed") {
        // Until it is closed, here or by the app's end.
        socket.use { runCatching { lines.forEachLine(each) } }
      }
    } catch (e: IOException) {
      socket.close()
      throw e
    }
    return socket
  }

  private companion object {
    const val ANSWER_MS = 5_000
    val PORT = Regex("\\[apksim] control port (\\d+)")
  }
}
