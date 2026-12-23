package ee.schimke.composeai.cli.simulator.remote

import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.net.http.WebSocket
import java.nio.ByteBuffer
import java.util.concurrent.CompletionStage
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread

/**
 * `remote adb`: a hosted session as a device on this machine's adb. The session is an adb device
 * where it runs; here a port on loopback takes adb's connection to it, and each such connection is
 * a WebSocket to the service, bytes both ways. Every tool that speaks to a device through adb works
 * on it from there on.
 */
internal class RemoteAdb(
  private val server: RemoteServer,
  private val out: PrintStream,
  private val err: PrintStream,
  /** Asks the person to allow this one session, and waits for the answer. */
  private val approve: () -> RemoteServer.AdbApproval,
  /** Runs `adb` with these arguments: its output, or null when there is no adb to run. */
  private val adb: (List<String>) -> String? = ::runAdb,
  private val pollMillis: Long = 1_000,
  private val watchMillis: Long = 5_000,
) {
  private val done = CountDownLatch(1)
  private val ended = AtomicBoolean(false)
  @Volatile private var session: RemoteServer.Session? = null
  @Volatile private var listener: ServerSocket? = null
  @Volatile private var connectedAs: String? = null

  /** Runs until the session ends or [close]; returns the exit status. */
  fun run(appId: String, mode: String?, version: String?, port: Int, connect: Boolean): Int {
    // Before the session: a port that is taken costs the server nothing.
    val local = ServerSocket(port, 50, InetAddress.getLoopbackAddress())
    listener = local
    val hook = Thread(::close)
    Runtime.getRuntime().addShutdownHook(hook)
    try {
      val started = server.start(appId, mode, version, adb = approve())
      session = started
      if (!started.adb) {
        throw IOException("${server.baseUrl} runs a version of the service without remote adb")
      }
      err.println(
        "[remote] session ${started.id}: $appId (${started.mode}" +
          (started.version?.let { ", $it" } ?: "") +
          ") on ${server.baseUrl}",
      )
      if (!awaitLive(started)) return 1
      thread(name = "remote-adb-accept", isDaemon = true) { accept(local, started) }
      val serial = "127.0.0.1:${local.localPort}"
      connect(serial, connect)
      // The last line of what a script waits for: the device's name to adb.
      out.println(serial)
      out.flush()
      return watch(started)
    } finally {
      close()
      runCatching { Runtime.getRuntime().removeShutdownHook(hook) }
    }
  }

  /** Disconnects adb and ends the session. */
  fun close() {
    if (!ended.compareAndSet(false, true)) return
    connectedAs?.let { runCatching { adb(listOf("disconnect", it)) } }
    runCatching { listener?.close() }
    session?.let { runCatching { server.end(it) } }
    done.countDown()
  }

  private fun awaitLive(session: RemoteServer.Session): Boolean {
    var last: String? = null
    while (!done.await(pollMillis, TimeUnit.MILLISECONDS)) {
      val stage = stage(session) ?: return false
      if (stage != last) err.println("[remote] $stage")
      last = stage
      if (stage == "live") return true
    }
    return false
  }

  /** Follows the session, which its status being read also keeps from counting as abandoned. */
  private fun watch(session: RemoteServer.Session): Int {
    while (!done.await(watchMillis, TimeUnit.MILLISECONDS)) stage(session) ?: return 1
    return 0
  }

  /** The session's stage, or null, said why, once it has ended. A lost poll is not an end. */
  private fun stage(session: RemoteServer.Session): String? {
    val status =
      try {
        server.status(session)
      } catch (e: RemoteServer.RemoteException) {
        if (e.status != 404) return "unknown"
        err.println(
          "[remote] the session ended: its time limit, or ten minutes with nothing sent to it",
        )
        return null
      } catch (_: IOException) {
        return "unknown"
      }
    val stage = status.string("stage") ?: "unknown"
    if (stage == "failed" || stage == "closed") {
      val why = listOfNotNull(status.string("code"), status.string("reason")).joinToString(": ")
      err.println("[remote] the session ended ($stage)" + if (why.isEmpty()) "" else ": $why")
      return null
    }
    return stage
  }

  private fun connect(serial: String, connect: Boolean) {
    val said = if (connect) adb(listOf("connect", serial)) else null
    if (said != null && "connected to" in said) {
      connectedAs = serial
      err.println("[remote] adb -s $serial is the device; Ctrl-C ends it")
      return
    }
    said?.let { err.println("[remote] adb connect: ${it.trim()}") }
    if (connect && said == null) err.println("[remote] no adb found on this machine")
    err.println("[remote] connect to it with: adb connect $serial (Ctrl-C ends it)")
  }

  private fun accept(local: ServerSocket, session: RemoteServer.Session) {
    while (true) {
      val socket = runCatching { local.accept() }.getOrNull() ?: return
      thread(name = "remote-adb-connection", isDaemon = true) {
        socket.use {
          try {
            carry(it, session)
          } catch (e: IOException) {
            if (!ended.get()) err.println("[remote] adb connection lost: ${e.message}")
          }
        }
      }
    }
  }

  /** One adb connection over a WebSocket of its own, until either end goes. */
  private fun carry(socket: Socket, session: RemoteServer.Session) {
    socket.tcpNoDelay = true
    val web =
      try {
        server.openAdb(session, FromDevice(socket))
      } catch (e: ExecutionException) {
        val why = generateSequence<Throwable>(e) { it.cause }.last().message ?: "$e"
        throw IOException("$why (a proxy that drops WebSocket upgrades does this)")
      }
    try {
      val buffer = ByteArray(MESSAGE_BYTES)
      while (true) {
        val n =
          try {
            socket.getInputStream().read(buffer)
          } catch (_: IOException) {
            -1 // Closed by the other direction, or by adb.
          }
        if (n < 0) break
        // Sent before the next read: what adb writes faster than the network takes waits in adb.
        web.sendBinary(ByteBuffer.wrap(buffer, 0, n), true).get()
      }
      web.sendClose(WebSocket.NORMAL_CLOSURE, "").get(CLOSE_SECONDS, TimeUnit.SECONDS)
    } catch (e: Exception) {
      if (e is ExecutionException && !socket.isClosed) throw IOException("${e.cause ?: e}")
    } finally {
      web.abort()
    }
  }

  /** The device's side: each message written to adb before the next is asked for. */
  private inner class FromDevice(private val socket: Socket) : WebSocket.Listener {
    override fun onBinary(web: WebSocket, data: ByteBuffer, last: Boolean): CompletionStage<*>? {
      try {
        val bytes = ByteArray(data.remaining()).also(data::get)
        socket.getOutputStream().write(bytes)
        web.request(1)
      } catch (_: IOException) {
        close()
      }
      return null
    }

    override fun onClose(web: WebSocket, code: Int, reason: String): CompletionStage<*>? {
      if (code != WebSocket.NORMAL_CLOSURE && reason.isNotEmpty() && !ended.get()) {
        err.println("[remote] adb connection refused: $reason")
      }
      close()
      return null
    }

    override fun onError(web: WebSocket, error: Throwable) = close()

    private fun close() {
      runCatching { socket.close() }
    }
  }

  companion object {
    private const val MESSAGE_BYTES = 64 * 1024
    private const val CLOSE_SECONDS = 2L
    private const val ADB_SECONDS = 30L

    /** The SDK's adb, else the one on `PATH`. */
    fun adbBinary(env: (String) -> String? = System::getenv): String =
      listOf("ANDROID_HOME", "ANDROID_SDK_ROOT")
        .mapNotNull { env(it)?.takeIf(String::isNotBlank) }
        .map { File(it, "platform-tools/adb") }
        .firstOrNull { it.isFile && it.canExecute() }
        ?.absolutePath ?: "adb"

    /** The adb server that the first command starts outlives this one, and needs none of them. */
    fun withoutCredentials(env: MutableMap<String, String>) {
      env.keys.removeIf { it.startsWith("ANDROID_SIMULATOR_") }
    }

    /**
     * To a file, not a pipe: the adb server that the first command starts keeps its output open.
     */
    private fun runAdb(args: List<String>): String? {
      val output = File.createTempFile("remote-adb-", ".txt")
      try {
        val process =
          ProcessBuilder(listOf(adbBinary()) + args)
            .also { withoutCredentials(it.environment()) }
            .redirectErrorStream(true)
            .redirectOutput(output)
            .start()
        if (!process.waitFor(ADB_SECONDS, TimeUnit.SECONDS)) process.destroyForcibly()
        return output.readText()
      } catch (_: IOException) {
        return null
      } finally {
        output.delete()
      }
    }
  }
}
