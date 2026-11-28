package ee.schimke.composeai.simulator.launch

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.util.concurrent.CopyOnWriteArrayList
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.contentOrNull

/**
 * The simulated Wearable Data Layer's hub for `android-simulator --pair`: a localhost socket each
 * paired simulator's `DataLayer` connects to, relaying every frame (a big-endian length, then one
 * JSON object) to the others. A device pair's Play services do the same over Bluetooth; here both
 * apps run in their own simulator JVM, so the hub is the only shared piece.
 *
 * The hub reads only a `hello`'s `from` and `package`, to tell the others with a `bye` when that
 * app's simulator goes away (a device of several apps, `--app`, is one node with an app per
 * simulator); everything else a frame means is the simulators' business.
 *
 * A device bus whose apps start on demand (`--apps <dir>`) passes [startOnDemand]: a request to an
 * app that is not connected is held, the app is started, and what was held goes to it once it says
 * `hello`, as the system starts an app's process for a call into it. [onFrame] sees every frame,
 * parsed (the directory's index learns each app's label and icons from it).
 */
public class DataLayerHub(
  private val log: (String) -> Unit = NO_LOG,
  /**
   * Called once for a package a request is addressed to that no simulator has joined as; true when
   * it is being started, and the hub then holds its requests until it joins.
   */
  private val startOnDemand: ((String) -> Boolean)? = null,
  private val onFrame: ((JsonObject) -> Unit)? = null,
) : AutoCloseable {

  /** The hub as it was before on-demand starts: kept for binary compatibility. */
  public constructor(log: (String) -> Unit) : this(log, null, null)

  /** Requests held for apps being started, by package. */
  private val held = HashMap<String, MutableList<ByteArray>>()

  private val server = ServerSocket(0, 8, InetAddress.getLoopbackAddress())
  private val connections = CopyOnWriteArrayList<Connection>()

  public val port: Int
    get() = server.localPort

  /** The simulators connected now. */
  public val connected: Int
    get() = connections.size

  private inner class Connection(val socket: Socket) {
    val out = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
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

  public fun start(): DataLayerHub {
    thread("datalayer-hub") {
      while (!server.isClosed) {
        val socket =
          try {
            server.accept()
          } catch (_: IOException) {
            return@thread
          }
        socket.tcpNoDelay = true
        val connection = Connection(socket)
        connections += connection
        thread("datalayer-hub-peer") { relay(connection) }
      }
    }
    return this
  }

  private fun relay(from: Connection) {
    try {
      DataInputStream(BufferedInputStream(from.socket.getInputStream())).use { input ->
        while (true) {
          val length = input.readInt()
          if (length < 0 || length > MAX_FRAME) throw IOException("bad frame length $length")
          val bytes = ByteArray(length)
          input.readFully(bytes)
          val parsed =
            if (from.node == null || startOnDemand != null || onFrame != null) parse(bytes)
            else null
          val type = (parsed?.get("type") as? JsonPrimitive)?.contentOrNull
          var joined: String? = null
          if (from.node == null && type == "hello") {
            synchronized(held) {
              from.node = (parsed!!["from"] as? JsonPrimitive)?.contentOrNull
              from.pkg = (parsed["package"] as? JsonPrimitive)?.contentOrNull
            }
            joined = from.node
          }
          if (log !== NO_LOG) log(summary(bytes))
          parsed?.let { frame -> onFrame?.let { runCatching { it(frame) } } }
          if (type == "request" && hold(parsed!!, bytes)) continue
          for (to in connections) if (to !== from) to.send(bytes)
          // What was held for the app that just joined, after its hello reached the others.
          joined?.let { node -> synchronized(held) { held.remove(node) }?.forEach(from::send) }
        }
      }
    } catch (_: EOFException) {
      // The simulator ended.
    } catch (e: IOException) {
      if (log !== NO_LOG) log("connection failed: $e")
    } finally {
      connections -= from
      runCatching { from.socket.close() }
      from.node?.let { node ->
        val pkg = from.pkg?.let { ""","package":${Json.encodeToString(it)}""" }.orEmpty()
        val bye = """{"type":"bye","from":${Json.encodeToString(node)}$pkg}""".toByteArray()
        if (log !== NO_LOG) log("$node left")
        for (to in connections) to.send(bye)
      }
    }
  }

  /**
   * Holds [bytes], a request, when its app is not connected and [startOnDemand] is starting it;
   * false when it is to be relayed now.
   */
  private fun hold(frame: JsonObject, bytes: ByteArray): Boolean {
    val start = startOnDemand ?: return false
    val to = (frame["to"] as? JsonPrimitive)?.contentOrNull ?: return false
    val first: Boolean
    synchronized(held) {
      if (connections.any { it.node == to }) return false
      val waiting = held[to]
      if (waiting != null) {
        waiting += bytes
        return true
      }
      first = true
      held[to] = mutableListOf(bytes)
    }
    if (first && !runCatching { start(to) }.getOrDefault(false)) {
      // Not an app this device can start: the request goes out as before, and nobody answers.
      val dropped = synchronized(held) { held.remove(to) }.orEmpty()
      for (each in dropped) for (connection in connections) connection.send(each)
    }
    return true
  }

  /**
   * [pkg] will not join (its simulator failed to start): the requests held for it fail, as a `bye`
   * fails what waits on an app that left.
   */
  public fun abandon(pkg: String) {
    val dropped = synchronized(held) { held.remove(pkg) } ?: return
    if (dropped.isEmpty()) return
    val bye = """{"type":"bye","from":${Json.encodeToString(pkg)}}""".toByteArray()
    for (connection in connections) connection.send(bye)
  }

  override fun close() {
    runCatching { server.close() }
    for (connection in connections) runCatching { connection.socket.close() }
  }

  public companion object {
    private val NO_LOG: (String) -> Unit = {}

    /** As the simulator side's `DataLayerLink.MAX_FRAME`. */
    public const val MAX_FRAME: Int = 64 * 1024 * 1024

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
