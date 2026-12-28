package ee.schimke.composeai.cli.simulator.aglose

import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * apksim's `audiowatch`: a connection of its own on which each write of the app's `AudioTrack`s is
 * a line. The client we are built with has no call for it, so this makes the connection itself.
 */
internal class AgloseSound {
  /** The client's own folder for the launch, which has the control channel's token. */
  @Volatile lateinit var folder: File
  private val port = CompletableFuture<Int>()

  /** A line that the launch printed. */
  fun heard(line: String) {
    if (!port.isDone) PORT.matchEntire(line)?.let { port.complete(it.groupValues[1].toInt()) }
  }

  fun open(heard: (AgloseMixer.Chunk) -> Unit): AutoCloseable {
    val socket =
      Socket(InetAddress.getLoopbackAddress(), port.get(ANSWER_MS.toLong(), TimeUnit.MILLISECONDS))
    try {
      val lines = socket.getInputStream().bufferedReader()
      socket.soTimeout = ANSWER_MS
      val token = File(folder, "token").readText().trim()
      socket.getOutputStream().write("auth $token\naudiowatch\n".toByteArray())
      if (lines.readLine() != "ok") throw IOException("apksim refused its own token")
      val answer = lines.readLine()
      if (answer != "ok audiowatch") throw AgloseCommandFailed("apksim: $answer")
      socket.soTimeout = 0
      thread(isDaemon = true, name = "aglose-audiowatch") {
        socket.use {
          // Until it is closed, here or by the app's end.
          runCatching { lines.forEachLine { AgloseAudio.chunk(it)?.let(heard) } }
        }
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
