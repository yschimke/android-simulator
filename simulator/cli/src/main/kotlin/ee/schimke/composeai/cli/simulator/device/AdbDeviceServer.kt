package ee.schimke.composeai.cli.simulator.device

import ee.schimke.composeai.cli.simulator.device.AdbWire.Message
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.Semaphore
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/**
 * The device end of the adb transport, as `adbd` (or an emulator's `adbd` behind its port 5555)
 * presents it: a host's adb server connects, the two exchange `CNXN`, and each `OPEN` names a
 * service (`shell:…`, `exec:…`, `sync:`, `abb_exec:…`) that [services] runs on a stream of its own.
 *
 * No `AUTH`: the device answers the host's `CNXN` with its own, as a device with `ro.adb.secure=0`
 * does, and it only listens on loopback.
 */
internal class AdbDeviceServer(
  port: Int,
  private val banner: () -> String,
  private val services: (String) -> AdbService?,
  private val log: (String) -> Unit = {},
) : AutoCloseable {

  private val server = ServerSocket(port, 50, InetAddress.getLoopbackAddress())

  /** The port listened on: the one asked for, or the system's choice for 0. */
  val port: Int = server.localPort
  private val connections = ConcurrentHashMap.newKeySet<Socket>()

  fun start(): AdbDeviceServer {
    thread("adb-accept-$port") {
      while (!server.isClosed) {
        val socket =
          try {
            server.accept()
          } catch (_: IOException) {
            break
          }
        connections += socket
        thread("adb-conn-$port") {
          try {
            serve(socket.getInputStream(), socket.getOutputStream())
          } finally {
            connections -= socket
            runCatching { socket.close() }
          }
        }
      }
    }
    return this
  }

  /** Speaks adb on a connection made some other way ([AdbTunnelClient]), until it ends. */
  fun serve(input: InputStream, output: OutputStream) {
    try {
      Connection(input, output).run()
    } catch (e: IOException) {
      log("connection closed: ${e.message}")
    }
  }

  override fun close() {
    runCatching { server.close() }
    connections.forEach { runCatching { it.close() } }
  }

  inner class Connection internal constructor(input: InputStream, output: OutputStream) {
    private val input = DataInputStream(input.buffered())
    private val output = BufferedOutputStream(output)
    private val streams = ConcurrentHashMap<Int, AdbStream>()
    private val onCloseCallbacks = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()
    private val nextId = AtomicInteger(1)
    @Volatile private var maxPayload = 4096
    @Volatile private var closed = false

    fun onClose(callback: () -> Unit): AutoCloseable {
      onCloseCallbacks += callback
      if (closed && onCloseCallbacks.remove(callback)) {
        runCatching { callback() }
      }
      return AutoCloseable { onCloseCallbacks.remove(callback) }
    }

    fun send(message: Message) = synchronized(output) { AdbWire.write(output, message) }

    fun run() {
      try {
        while (true) {
          val message = AdbWire.read(input)
          when (message.command) {
            AdbWire.A_CNXN -> {
              maxPayload = message.arg1.coerceIn(4096, AdbWire.MAX_PAYLOAD)
              log("CNXN from host: ${String(message.data).trimEnd('\u0000')}")
              send(
                Message(
                  AdbWire.A_CNXN,
                  AdbWire.VERSION,
                  AdbWire.MAX_PAYLOAD,
                  (banner() + "\u0000").toByteArray(),
                ),
              )
            }
            AdbWire.A_OPEN -> open(message)
            AdbWire.A_OKAY -> streams[message.arg1]?.acknowledged(message.arg0)
            AdbWire.A_WRTE -> {
              val stream = streams[message.arg1]
              if (stream == null) {
                send(Message(AdbWire.A_CLSE, 0, message.arg0))
              } else {
                // OKAY first: once the data is queued, the stream's socket can reply or close,
                // and its CLSE must not reach the host before this WRTE's OKAY.
                send(Message(AdbWire.A_OKAY, stream.localId, stream.remoteId))
                stream.received(message.data)
              }
            }
            AdbWire.A_CLSE -> streams.remove(message.arg1)?.closedByHost()
            AdbWire.A_AUTH,
            AdbWire.A_STLS -> log("ignoring ${AdbWire.name(message.command)}")
            else -> log("unknown command ${AdbWire.name(message.command)}")
          }
        }
      } finally {
        closed = true
        streams.values.forEach { it.closedByHost() }
        val callbacks = onCloseCallbacks.toList()
        onCloseCallbacks.clear()
        callbacks.forEach { runCatching { it() } }
      }
    }

    private fun open(message: Message) {
      val name = AdbWire.service(message.data)
      val service = services(name)
      log("OPEN $name${if (service == null) " (refused)" else ""}")
      if (service == null) {
        send(Message(AdbWire.A_CLSE, 0, message.arg0))
        return
      }
      val stream = AdbStream(nextId.getAndIncrement(), message.arg0, name, this)
      streams[stream.localId] = stream
      thread("adb-$name".take(60)) {
        try {
          val accepted = service.accept()
          if (accepted == null) {
            log("refused $name")
            stream.refuse()
            return@thread
          }
          // A host that has gone is not a reason to skip the service: it finds the stream closed,
          // and closes what accepting it opened.
          runCatching { send(Message(AdbWire.A_OKAY, stream.localId, stream.remoteId)) }
          accepted.run(stream)
        } catch (e: Exception) {
          log("$name failed: $e")
        } finally {
          stream.close()
          streams.remove(stream.localId)
        }
      }
    }

    /**
     * Opens a device-initiated stream to the host adb server (used by `adb reverse` when a client
     * connects to a reversed port on the device). Returns null if the host refuses (`CLSE`) or does
     * not acknowledge within [timeoutMs].
     */
    fun openRemote(service: String, timeoutMs: Long = 5_000): AdbStream? {
      val ack = java.util.concurrent.CompletableFuture<Boolean>()
      val stream = AdbStream(nextId.getAndIncrement(), 0, service, this, openAck = ack)
      streams[stream.localId] = stream
      try {
        send(Message(AdbWire.A_OPEN, stream.localId, 0, (service + "\u0000").toByteArray()))
        val accepted =
          try {
            ack.get(timeoutMs, TimeUnit.MILLISECONDS)
          } catch (_: Exception) {
            false
          }
        if (!accepted) {
          streams.remove(stream.localId)
          return null
        }
        return stream
      } catch (_: Exception) {
        streams.remove(stream.localId)
        return null
      }
    }

    internal fun removeStream(localId: Int) {
      streams.remove(localId)
    }

    val payload: Int
      get() = maxPayload
  }

  /**
   * One open service. [input] is what the host writes; [write] sends to the host, one `WRTE` at a
   * time, each waiting for the host's `OKAY` as the protocol requires.
   */
  inner class AdbStream
  internal constructor(
    val localId: Int,
    initialRemoteId: Int,
    val service: String,
    internal val connection: Connection,
    private val openAck: java.util.concurrent.CompletableFuture<Boolean>? = null,
  ) {
    @Volatile
    var remoteId: Int = initialRemoteId
      private set

    private val incoming = LinkedBlockingQueue<ByteArray>()
    private val window = Semaphore(if (openAck == null) 1 else 0)
    private val writeLock = Any()
    private val clseSent = java.util.concurrent.atomic.AtomicBoolean(false)
    @Volatile private var closed = false

    /** Whether either side has closed it: nothing written now arrives. */
    val isClosed: Boolean
      get() = closed

    val input: InputStream =
      object : InputStream() {
        private var current: ByteArray = AdbWire.EMPTY
        private var at = 0

        override fun read(): Int {
          val one = ByteArray(1)
          return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xff
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
          if (len == 0) return 0
          while (at >= current.size) {
            val next = incoming.take()
            if (next === EOF) {
              incoming.put(EOF)
              return -1
            }
            current = next
            at = 0
          }
          val n = minOf(len, current.size - at)
          System.arraycopy(current, at, b, off, n)
          at += n
          return n
        }
      }

    val output: OutputStream =
      object : OutputStream() {
        override fun write(b: Int) = write(byteArrayOf(b.toByte()))

        override fun write(b: ByteArray, off: Int, len: Int) =
          this@AdbStream.write(b.copyOfRange(off, off + len))
      }

    fun write(data: ByteArray) {
      synchronized(writeLock) {
        var at = 0
        while (at < data.size) {
          val n = minOf(connection.payload, data.size - at)
          while (!window.tryAcquire(200, TimeUnit.MILLISECONDS)) {
            if (closed) throw IOException("stream closed by host")
          }
          if (closed) throw IOException("stream closed by host")
          connection.send(Message(AdbWire.A_WRTE, localId, remoteId, data.copyOfRange(at, at + n)))
          at += n
        }
      }
    }

    fun write(text: String) = write(text.toByteArray())

    internal fun received(data: ByteArray) {
      if (data.isNotEmpty()) incoming.put(data)
    }

    internal fun acknowledged(remote: Int) {
      if (openAck != null && !openAck.isDone) {
        remoteId = remote
        if (window.availablePermits() == 0) window.release()
        openAck.complete(true)
        return
      }
      if (remote == remoteId && window.availablePermits() == 0) window.release()
    }

    internal fun closedByHost() {
      closed = true
      openAck?.complete(false)
      incoming.put(EOF)
      if (window.availablePermits() == 0) window.release()
    }

    /** Answers the host's `OPEN` with the one `CLSE` that says the stream never opened. */
    internal fun refuse() {
      closed = true
      incoming.put(EOF)
      if (clseSent.compareAndSet(false, true)) {
        connection.send(Message(AdbWire.A_CLSE, 0, remoteId))
      }
    }

    /** Waits (briefly) for the last `WRTE` to be acknowledged, then closes the stream. */
    fun close() {
      openAck?.complete(false)
      if (!closed) {
        window.tryAcquire(2, TimeUnit.SECONDS)
        closed = true
        incoming.put(EOF)
      }
      if (remoteId != 0 && clseSent.compareAndSet(false, true)) {
        runCatching { connection.send(Message(AdbWire.A_CLSE, localId, remoteId)) }
      }
      connection.removeStream(localId)
    }
  }

  private companion object {
    val EOF = ByteArray(0)

    fun thread(name: String, body: () -> Unit) =
      Thread(body, name).apply {
        isDaemon = true
        start()
      }
  }
}

/** A service the device runs on an opened stream; returning closes it. */
internal fun interface AdbService {
  fun run(stream: AdbDeviceServer.AdbStream)

  /**
   * What to run on the stream, asked before the host hears `OKAY`; null refuses the stream with
   * `CLSE`. A service that needs a connection makes it here, as `adbd` does: a client such as
   * Maestro opens `tcp:<port>` until it is accepted, and takes that for its server being up.
   */
  fun accept(): AdbService? = this
}
