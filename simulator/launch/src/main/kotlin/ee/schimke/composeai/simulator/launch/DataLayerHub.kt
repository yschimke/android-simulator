package ee.schimke.composeai.simulator.launch

import ee.schimke.composeai.simulator.launch.sandbox.ChannelStreams
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.channels.ServerSocketChannel
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The hub of `sim-transport/1` (docs/schema/sim-transport.schema.json): a localhost socket (or a
 * Unix socket) each simulator connects to, one per device bus and one for a pair's Data Layer.
 * Frames are a big-endian length, then one JSON object. A frame with a `to` goes to the connections
 * that said `hello` as that node, one without to every other connection: a device pair's Play
 * services do the same over Bluetooth, and here each app runs in its own simulator JVM, so the hub
 * is the only shared piece.
 *
 * The hub reads a frame's `to`, and a `hello`'s `from` and `package`, to tell the others with a
 * `bye` when that app's simulator goes away (a device of several apps, `--app`, is one node with an
 * app per simulator); everything else a frame means is the simulators' business.
 *
 * A device bus whose apps start on demand (`--apps <dir>`) passes [startOnDemand]: a request to an
 * app that is not connected is held, the app is started, and what was held goes to it once it says
 * `hello`, as the system starts an app's process for a call into it. [onFrame] sees every frame,
 * parsed (the directory's index learns each app's label and icons from it).
 *
 * With [WIRE_LOG_ENV] set to a directory, the hub records every frame it routes there, its own
 * `bye`s included, one JSON object a line, in a file of its own: `scripts/wire_check.py` validates
 * such a recording against the published contracts (docs/schema).
 */
public class DataLayerHub(
  private val log: (String) -> Unit = NO_LOG,
  /**
   * Called once for a package a request is addressed to that no simulator has joined as; true when
   * it is being started, and the hub then holds its requests until it joins.
   */
  private val startOnDemand: ((String) -> Boolean)? = null,
  private val onFrame: ((JsonObject) -> Unit)? = null,
  /**
   * The most simulators connected at once: one per app that can join, and a few more. A connection
   * beyond it is closed as it arrives, as is one that does not say `hello` within
   * [HELLO_DEADLINE_MILLIS]: each costs a thread in this process.
   */
  private val maxConnections: Int = DEFAULT_MAX_CONNECTIONS,
) : AutoCloseable {

  /** The hub as it was before on-demand starts: kept for binary compatibility. */
  public constructor(log: (String) -> Unit) : this(log, null, null)

  /** The hub as it was before its connection limit: kept for binary compatibility. */
  public constructor(
    log: (String) -> Unit,
    startOnDemand: ((String) -> Boolean)?,
    onFrame: ((JsonObject) -> Unit)?,
  ) : this(log, startOnDemand, onFrame, DEFAULT_MAX_CONNECTIONS)

  /** Where [WIRE_LOG_ENV] says to record the frames routed; null when it is not set. */
  private val recording: WireLog? = WireLog.open(System.getenv(WIRE_LOG_ENV))

  /** [HELLO_DEADLINE_MILLIS], shorter in tests. */
  internal var helloDeadlineMillis: Long = HELLO_DEADLINE_MILLIS

  /** Frames held for nodes not joined yet, by node, and their bytes in all. */
  private val held = HashMap<String, Held>()
  private var heldBytes = 0L

  /** The loopback listener, once [start] opened it; none for a hub that is [listenOn]'s only. */
  @Volatile private var server: ServerSocket? = null
  private val connections = CopyOnWriteArrayList<Connection>()

  /** The loopback port [start] listens on; -1 for a hub on a Unix socket only ([startOn]). */
  public val port: Int
    get() = server?.localPort ?: -1

  /** The Unix socket the hub also listens on ([listenOn]), if any. */
  @Volatile
  public var socket: File? = null
    private set

  private var unixServer: ServerSocketChannel? = null
  private val extraUnixServers = CopyOnWriteArrayList<Pair<File, ServerSocketChannel>>()

  /** The simulators connected now. */
  public val connected: Int
    get() = connections.size

  private inner class Connection(
    val input: InputStream,
    output: OutputStream,
    private val channel: Closeable,
  ) {
    val out = DataOutputStream(BufferedOutputStream(output))

    fun close() {
      runCatching { channel.close() }
    }

    @Volatile var node: String? = null
    @Volatile var pkg: String? = null

    fun send(bytes: ByteArray) {
      synchronized(out) {
        try {
          out.writeInt(bytes.size)
          out.write(bytes)
          out.flush()
        } catch (_: IOException) {
          // Its reader notices the socket is gone and removes it.
        }
      }
    }
  }

  /** Listens on a loopback port, for simulators that share this host's network. */
  public fun start(): DataLayerHub {
    val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress()).also { this.server = it }
    thread("datalayer-hub") {
      while (!server.isClosed) {
        val socket =
          try {
            server.accept()
          } catch (_: IOException) {
            return@thread
          }
        socket.tcpNoDelay = true
        accepted(Connection(socket.getInputStream(), socket.getOutputStream(), socket))
      }
    }
    return this
  }

  /**
   * Also listen on a Unix socket at [path], for simulators that cannot reach this host's loopback:
   * a sandboxed one has a network namespace of its own, and is given the socket's path (its
   * directory bound in) where others get [port]. The file is replaced if it exists, and removed on
   * [close].
   */
  public fun listenOn(path: File): DataLayerHub {
    check(unixServer == null) { "the hub listens on ${socket} already" }
    val (file, channel) = bindUnix(path)
    unixServer = channel
    socket = file
    acceptUnix(channel)
    return this
  }

  /**
   * Opens an additional Unix socket listener at [path] feeding into this same hub. Used when a
   * paired session binds a second sandboxed pooled JVM whose pre-created `share/` directory is
   * separate from the session's primary `shared` directory. Closed and removed on [close].
   */
  public fun addListener(path: File): File {
    val (file, channel) = bindUnix(path)
    extraUnixServers += file to channel
    acceptUnix(channel)
    return file
  }

  private fun bindUnix(path: File): Pair<File, ServerSocketChannel> {
    val file = path.absoluteFile
    file.parentFile?.mkdirs()
    file.delete()
    val channel = ServerSocketChannel.open(StandardProtocolFamily.UNIX)
    try {
      // A path over the platform's limit for a socket fails here, or in naming it.
      channel.bind(UnixDomainSocketAddress.of(file.toPath()))
    } catch (e: Throwable) {
      runCatching { channel.close() }
      throw e
    }
    return file to channel
  }

  private fun acceptUnix(channel: ServerSocketChannel) {
    thread("datalayer-hub-unix") {
      while (channel.isOpen) {
        val client =
          try {
            channel.accept()
          } catch (_: IOException) {
            return@thread
          }
        accepted(Connection(ChannelStreams.input(client), ChannelStreams.output(client), client))
      }
    }
  }

  /**
   * Listens on the Unix socket [path] alone, with no loopback port: for sandboxed simulators, which
   * reach nothing else, so a port would only be open to the rest of this host.
   */
  public fun startOn(path: File): DataLayerHub = listenOn(path)

  /** Where a simulator is told to connect: [socket]'s path when listening on one, else [port]. */
  public val address: String
    get() = socket?.path ?: port.toString()

  private fun accepted(connection: Connection) {
    synchronized(connections) {
      if (connections.size >= maxConnections) {
        if (log !== NO_LOG) log("refused a connection: $maxConnections connected")
        connection.close()
        return
      }
      connections += connection
    }
    // One that never says hello is not a simulator, and holds a thread here for nothing.
    DEADLINES.schedule(
      { if (connection.node == null) connection.close() },
      helloDeadlineMillis,
      java.util.concurrent.TimeUnit.MILLISECONDS,
    )
    thread("datalayer-hub-peer") { relay(connection) }
  }

  /**
   * The next frame's [length] bytes, in a buffer that grows only as they arrive: allocated whole
   * from its length, a frame need only be announced to cost its size here.
   */
  private fun readFrame(input: DataInputStream, length: Int): ByteArray {
    var bytes = ByteArray(minOf(length, READ_CHUNK))
    var read = 0
    while (read < length) {
      if (read == bytes.size) bytes = bytes.copyOf(minOf(length, bytes.size * 2))
      val n = input.read(bytes, read, bytes.size - read)
      if (n < 0) throw EOFException()
      read += n
    }
    return bytes
  }

  private fun relay(from: Connection) {
    try {
      DataInputStream(BufferedInputStream(from.input)).use { input ->
        while (true) {
          val length = input.readInt()
          if (length < 0 || length > MAX_FRAME) throw IOException("bad frame length $length")
          val bytes = readFrame(input, length)
          // Read once here, for its `to`, rather than by every connection it would otherwise reach.
          val parsed = parse(bytes)
          val type = (parsed?.get("type") as? JsonPrimitive)?.contentOrNull
          val to = (parsed?.get("to") as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull
          var joined: String? = null
          if (from.node == null && type == "hello") {
            synchronized(held) {
              from.node = (parsed!!["from"] as? JsonPrimitive)?.contentOrNull
              from.pkg = (parsed["package"] as? JsonPrimitive)?.contentOrNull
              // What waits for it is now its, at whatever deadline.
              from.node?.let { held[it]?.draining = true }
            }
            joined = from.node
          }
          if (log !== NO_LOG) log(summary(bytes))
          parsed?.let { recording?.write(it.toString()) }
          parsed?.let { frame -> onFrame?.let { runCatching { it(frame) } } }
          if (hold(from, type, to, bytes)) continue
          route(from, to, bytes)
          // What was held for the app that just joined, after its hello reached the others.
          joined?.let { node -> drain(node, from) }
        }
      }
    } catch (_: EOFException) {
      // The simulator ended.
    } catch (e: IOException) {
      if (log !== NO_LOG) log("connection failed: $e")
    } finally {
      connections -= from
      from.close()
      // What it sent that is still held goes nowhere, as frames in flight when it left: delivered
      // later, they would reach their node after its bye, which forgets what they would act on.
      synchronized(held) {
        for (waiting in held.values) {
          waiting.frames.removeAll { (sender, bytes) ->
            (sender === from).also { if (it) heldBytes -= bytes.size }
          }
        }
      }
      from.node?.let { node ->
        val pkg = from.pkg?.let { ""","package":${Json.encodeToString(it)}""" }.orEmpty()
        val bye = """{"type":"bye","from":${Json.encodeToString(node)}$pkg}""".toByteArray()
        recording?.write(bye.decodeToString())
        if (log !== NO_LOG) log("$node left")
        for (to in connections) to.send(bye)
      }
    }
  }

  /**
   * Sends [bytes] from [from] on: to each connection that said `hello` as [to], or with no [to] to
   * every other connection.
   */
  private fun route(from: Connection, to: String?, bytes: ByteArray) {
    var sent = false
    for (connection in connections) {
      if (connection === from || (to != null && connection.node != to)) continue
      connection.send(bytes)
      sent = true
    }
    // The node left between the hold's check and here.
    if (!sent && to != null && log !== NO_LOG) log("dropped a frame to $to: not connected")
  }

  /**
   * Holds [bytes], a frame for [to], when no connection has said `hello` as [to] yet: it goes to
   * the first that does. A node connects before its hello is read, so a frame sent the moment it
   * connects (to the world, whose address every app knows) would otherwise be lost. What is held
   * for a node that does not join within [helloDeadlineMillis] is dropped. A request with
   * [startOnDemand] starts its app, which joins when it has started, however long that takes. False
   * when the frame is to be routed now.
   */
  private fun hold(from: Connection, type: String?, to: String?, bytes: ByteArray): Boolean {
    if (to == null) return false
    val waiting: Held
    val fresh: Boolean
    var start: ((String) -> Boolean)? = null
    synchronized(held) {
      val joined = connections.any { it.node == to }
      // Joined, it is sent frames as they come, once what was held for it has gone first.
      if (joined && held[to] == null) return false
      // A reply answers a node that joined to ask: not joined, it left, and the reply is not for
      // whichever process joins as it next (whose ids start again).
      if (!joined && type == "reply") {
        if (log !== NO_LOG) log("dropped a reply to $to: it left")
        return true
      }
      // Held for a node the sender may itself keep from ever joining: bounded, and over that the
      // frame is dropped, as one to a node that never answers.
      if (heldBytes + bytes.size > MAX_HELD_BYTES) {
        if (log !== NO_LOG) log("dropped a frame to $to: $MAX_HELD_BYTES bytes held")
        return true
      }
      heldBytes += bytes.size
      val existing = held[to]
      fresh = existing == null
      waiting = existing ?: Held().also { held[to] = it }
      waiting.frames += from to bytes
      // The first request starts the app, whatever else already waits for it.
      if (type == "request" && !waiting.starting && startOnDemand != null) {
        waiting.starting = true
        start = startOnDemand
      }
    }
    start?.let { if (runCatching { it(to) }.getOrDefault(false)) return true }
    if (start != null) synchronized(held) { waiting.starting = false }
    // Not an app this device starts: it has until the hello deadline to join.
    if (fresh || start != null) {
      DEADLINES.schedule(
        {
          val dropped =
            synchronized(held) {
              if (held[to] !== waiting || waiting.starting || waiting.draining) return@schedule
              release(to)
            }
          if (dropped != null && log !== NO_LOG) log("dropped ${dropped.size} frame(s) to $to")
        },
        helloDeadlineMillis,
        java.util.concurrent.TimeUnit.MILLISECONDS,
      )
    }
    return true
  }

  /**
   * Sends [to], which just joined as [node], what was held for it, and what comes for it while that
   * goes, in order: until it is all sent, frames for [node] join the queue rather than overtake it.
   */
  private fun drain(node: String, to: Connection) {
    while (true) {
      val batch =
        synchronized(held) {
          val waiting = held[node] ?: return
          if (waiting.frames.isEmpty()) {
            held.remove(node)
            return
          }
          val frames = waiting.frames.map { it.second }
          waiting.frames.clear()
          heldBytes -= frames.sumOf { it.size.toLong() }
          frames
        }
      batch.forEach(to::send)
    }
  }

  /**
   * Frames held for one node, with the connection each came from; [starting] once [startOnDemand]
   * is starting its app, [draining] once it has joined and they are being sent to it.
   */
  private class Held {
    val frames = mutableListOf<Pair<Connection, ByteArray>>()
    var starting = false
    var draining = false
  }

  /**
   * [pkg] will not join (its simulator failed to start): the requests held for it fail, as a `bye`
   * fails what waits on an app that left.
   */
  public fun abandon(pkg: String) {
    val dropped = release(pkg) ?: return
    if (dropped.isEmpty()) return
    val bye = """{"type":"bye","from":${Json.encodeToString(pkg)}}""".toByteArray()
    recording?.write(bye.decodeToString())
    for (connection in connections) connection.send(bye)
  }

  /** Takes what was held for [pkg], no longer counted against [MAX_HELD_BYTES]. */
  private fun release(pkg: String): List<ByteArray>? =
    synchronized(held) {
      held
        .remove(pkg)
        ?.frames
        ?.map { it.second }
        ?.also { list -> heldBytes -= list.sumOf { it.size.toLong() } }
    }

  override fun close() {
    runCatching { server?.close() }
    runCatching { unixServer?.close() }
    socket?.delete()
    for ((file, channel) in extraUnixServers) {
      runCatching { channel.close() }
      file.delete()
    }
    extraUnixServers.clear()
    for (connection in connections) connection.close()
    recording?.close()
  }

  public companion object {
    private val NO_LOG: (String) -> Unit = {}

    /**
     * A directory to record each hub's frames in, for `scripts/wire_check.py`: a debug mode for the
     * wire contracts, off unless set.
     */
    public const val WIRE_LOG_ENV: String = "SIM_WIRE_LOG"

    /** As the simulator side's `DataLayerLink.MAX_FRAME`. */
    public const val MAX_FRAME: Int = 64 * 1024 * 1024

    /** [maxConnections] when not told otherwise. */
    public const val DEFAULT_MAX_CONNECTIONS: Int = 64

    /** How long a connection has to say `hello`. */
    public const val HELLO_DEADLINE_MILLIS: Long = 30_000

    /** The most bytes of frames held, in all, for nodes not joined yet. */
    public const val MAX_HELD_BYTES: Long = 4L * 1024 * 1024

    private const val READ_CHUNK = 64 * 1024

    private val DEADLINES =
      java.util.concurrent.Executors.newSingleThreadScheduledExecutor { runnable ->
        Thread(runnable, "datalayer-hub-deadlines").apply { isDaemon = true }
      }

    private fun parse(bytes: ByteArray): JsonObject? = runCatching {
      Json.parseToJsonElement(bytes.decodeToString()) as? JsonObject
    }
      .getOrNull()

    /** The node a `hello` frame announces, or null for any other frame. */
    internal fun helloFrom(bytes: ByteArray): String? {
      val frame = parse(bytes) ?: return null
      if ((frame["type"] as? JsonPrimitive)?.contentOrNull != "hello") return null
      return (frame["from"] as? JsonPrimitive)?.contentOrNull
    }

    /** The app a `hello` frame announces, or null for any other frame or one with none. */
    internal fun helloPackage(bytes: ByteArray): String? {
      val frame = parse(bytes) ?: return null
      if ((frame["type"] as? JsonPrimitive)?.contentOrNull != "hello") return null
      return (frame["package"] as? JsonPrimitive)?.contentOrNull
    }

    /** One line about a frame, for `--verbose`: type, from → to, path. */
    internal fun summary(bytes: ByteArray): String {
      val frame = parse(bytes) ?: return "unreadable frame of ${bytes.size} bytes"
      fun field(name: String) = (frame[name] as? JsonPrimitive)?.contentOrNull
      return buildString {
        append(field("type"))
        append(' ')
        append(field("from"))
        field("to")?.let { append(" → ").append(it) }
        (field("path") ?: field("uri"))?.let { append(' ').append(it) }
        append(" (${bytes.size} bytes)")
      }
    }

    private fun thread(name: String, body: () -> Unit) =
      Thread(body, name).apply {
        isDaemon = true
        start()
      }
  }
}

/** A hub's recording: one frame a line, in order, in a file of its own under the directory. */
internal class WireLog private constructor(private val out: java.io.Writer) {

  fun write(frame: String) {
    synchronized(this) {
      runCatching {
        out.write(frame)
        out.write("\n")
        out.flush()
      }
    }
  }

  fun close() {
    synchronized(this) { runCatching { out.close() } }
  }

  companion object {
    private val next = java.util.concurrent.atomic.AtomicInteger()

    fun open(directory: String?): WireLog? {
      if (directory.isNullOrBlank()) return null
      val dir = File(directory).apply { mkdirs() }
      val name = "hub-${ProcessHandle.current().pid()}-${next.incrementAndGet()}.jsonl"
      return WireLog(File(dir, name).bufferedWriter())
    }
  }
}
