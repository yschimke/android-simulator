package ee.schimke.composeai.simulator.world

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.TimeoutException
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * Notification bridging between a paired phone's and watch's worlds, as the Wear OS app and Play
 * services bridge a phone's notifications to its watch (`docs/design/SIMULATOR_SYSUI_WORLD.md` →
 * The watch). The worlds speak over the pair's Data Layer hub, in `wear-datalayer/1`'s frames with
 * `package` `android`, which no app's Data Layer takes:
 * - the phone's world ([sends]) sends [NOTIFICATIONS], every notification it bridges, after each
 *   change to its list and to a world that joins the hub (its `hello`);
 * - the watch's world lists them after its own, each with the `node` that bridged it, and a
 *   person's act on one goes back to that node as [ACT], answered by [ACT_RESULT]: the phone's
 *   world does it as it does an act from its own shade, so a tap starts the phone's activity, a
 *   dismissal removes the phone's notification (and with it the watch's), a reply reaches the phone
 *   app's `RemoteInput`.
 *
 * The phone bridges what a device does: a shown notification that is neither `localOnly` nor
 * ongoing. The watch drops what its own apps asked `BridgingManager` not to show ([CONFIG], from
 * the watch app of the same package): all of the package's, or those of an excluded bridge tag.
 */
public class NotificationBridge(
  private val notifications: NotificationService,
  /** This device's node on the Data Layer: `<device>-sim`, as its apps' Data Layer names it. */
  public val node: String,
  /** Whether this device bridges its notifications to its peers: a phone's world does. */
  private val sends: Boolean,
  private val log: (String) -> Unit = {},
) : WorldOps, NotificationService.Bridged, AutoCloseable {

  /** A watch app's `BridgingManager` config for its phone app's notifications. */
  private class Config(val enabled: Boolean, val excludedTags: Set<String>)

  override val ops: Set<String> = setOf(CONFIG)

  private val received = ConcurrentHashMap<String, List<JsonObject>>()
  private val configs = ConcurrentHashMap<String, Config>()

  /** Held while a list is taken and sent. */
  private val listing = Any()
  private val waiting = ConcurrentHashMap<Long, CompletableFuture<JsonObject>>()
  private val ids = AtomicLong()
  private val acts = Executors.newCachedThreadPool {
    Thread(it, "bridge-act").apply { isDaemon = true }
  }
  @Volatile private var socket: Socket? = null
  @Volatile private var output: DataOutputStream? = null

  init {
    notifications.bridged = this
    if (sends) notifications.onChange { sendList(null) }
  }

  /** Joins the pair's Data Layer hub on [port], and says so to the other worlds. */
  public fun connect(port: Int): NotificationBridge {
    val socket = Socket(InetAddress.getLoopbackAddress(), port)
    socket.tcpNoDelay = true
    this.socket = socket
    output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
    Thread({ read(DataInputStream(BufferedInputStream(socket.getInputStream()))) }, "bridge-link")
      .apply {
        isDaemon = true
        start()
      }
    // The hub's hello: it keeps the link, and tells the others with a `bye` when it goes.
    send(frame(HELLO, null) {})
    if (sends) sendList(null)
    return this
  }

  override fun posts(): List<JsonObject> =
    received.values.flatten().filter { post ->
      val config = configs[post.string("package")] ?: return@filter true
      config.enabled && post.string("bridgeTag") !in config.excludedTags
    }

  override fun act(node: String, body: JsonObject): JsonObject {
    if (!received.containsKey(node))
      throw BusError.illegalState("$node bridges no notifications here")
    val id = ids.incrementAndGet()
    val answer = CompletableFuture<JsonObject>()
    waiting[id] = answer
    send(
      frame(ACT, node) {
        put("requestId", id)
        put("body", body)
      },
    )
    return try {
      answer.get(ACT_TIMEOUT_SECONDS, TimeUnit.SECONDS)
    } catch (e: TimeoutException) {
      throw BusError.timedOut("$node did not answer $ACT")
    } catch (e: ExecutionException) {
      throw BusError.of(e)
    } finally {
      waiting.remove(id)
    }
  }

  override fun onRequest(op: String, body: JsonObject, call: WorldCall): JsonObject {
    if (op != CONFIG) throw BusError.noOp("no op $op")
    val pkg = body.string("package") ?: throw BusError.badRequest("a config names its package")
    if (call.pkg != null && call.pkg != pkg) {
      throw BusError.denied("${call.pkg} cannot configure $pkg's bridging")
    }
    val enabled =
      (body["enabled"] as? JsonPrimitive)?.booleanOrNull
        ?: throw BusError.badRequest("a config says whether bridging is enabled")
    val tags =
      (body["excludedTags"] as? JsonArray).orEmpty().mapNotNull {
        (it as? JsonPrimitive)?.contentOrNull
      }
    configs[pkg] = Config(enabled, tags.toSet())
    notifications.bridgedChanged()
    return JsonObject(emptyMap())
  }

  /** Each notification this device bridges, as its peers list it: without its drawings. */
  private fun bridgeable(): List<JsonObject> =
    notifications
      .notifications()
      .filter { it.shown && !it.body.flag("localOnly") && !it.body.flag("ongoing") }
      // A phone's drawings are its shade's width: a watch draws its own from the post.
      .map { JsonObject(it.body - "views") }

  private fun sendList(to: String?) {
    if (output == null) return
    // Each list replaces the last: one taken before another must not be sent after it.
    synchronized(listing) {
      val list = bridgeable()
      send(
        frame(NOTIFICATIONS, to) { put("notifications", buildJsonArray { list.forEach(::add) }) },
      )
    }
  }

  private fun read(input: DataInputStream) {
    try {
      while (true) {
        val length = input.readInt()
        if (length < 0 || length > MAX_FRAME) throw IOException("frame of $length bytes")
        val bytes = ByteArray(length)
        input.readFully(bytes)
        val frame =
          runCatching { Json.parseToJsonElement(bytes.decodeToString()).jsonObject }.getOrNull()
            ?: continue
        runCatching { receive(frame) }.onFailure { log("bridge: ${frame.string("type")}: $it") }
      }
    } catch (_: EOFException) {
      // The hub closed.
    } catch (e: IOException) {
      if (output != null) log("bridge: $e")
    } finally {
      for (answer in waiting.values) answer.completeExceptionally(BusError.gone("hub closed"))
    }
  }

  private fun receive(frame: JsonObject) {
    val from = frame.string("from") ?: return
    val to = frame.string("to")
    if (from == node || (to != null && to != node) || frame.string("package") != World.SYSTEM) {
      return
    }
    when (frame.string("type")) {
      HELLO -> if (sends) sendList(from)
      BYE ->
        if (received.remove(from) != null) {
          for (answer in waiting.values) answer.completeExceptionally(BusError.gone("$from left"))
          notifications.bridgedChanged()
        }
      NOTIFICATIONS ->
        if (!sends) {
          val posts =
            (frame["notifications"] as? JsonArray).orEmpty().mapNotNull { post ->
              (post as? JsonObject)?.let { JsonObject(it + ("node" to JsonPrimitive(from))) }
            }
          received[from] = posts
          notifications.bridgedChanged()
        }
      ACT -> {
        if (!sends) return
        val id = (frame["requestId"] as? JsonPrimitive)?.longOrNull ?: return
        val body = frame["body"] as? JsonObject ?: return
        // Off the link's thread: the owner's answer can take a while, and frames keep coming.
        acts.execute {
          val answer = runCatching { notifications.act(body) }
          send(
            frame(ACT_RESULT, from) {
              put("requestId", id)
              answer.fold(
                { put("body", it) },
                { put("error", BusError.of(it).toJson()) },
              )
            },
          )
        }
      }
      ACT_RESULT -> {
        val id = (frame["requestId"] as? JsonPrimitive)?.longOrNull ?: return
        val answer = waiting[id] ?: return
        val error = frame["error"] as? JsonObject
        if (error != null) answer.completeExceptionally(BusError.fromJson(error))
        else answer.complete(frame["body"] as? JsonObject ?: JsonObject(emptyMap()))
      }
    }
  }

  private fun frame(
    type: String,
    to: String?,
    fields: kotlinx.serialization.json.JsonObjectBuilder.() -> Unit,
  ): JsonObject = buildJsonObject {
    put("type", type)
    put("from", node)
    if (to != null) put("to", to)
    put("package", World.SYSTEM)
    fields()
  }

  private fun send(frame: JsonObject) {
    val out = output ?: return
    val bytes = frame.toString().encodeToByteArray()
    synchronized(out) {
      try {
        out.writeInt(bytes.size)
        out.write(bytes)
        out.flush()
      } catch (e: IOException) {
        log("bridge: send: $e")
      }
    }
  }

  override fun close() {
    output = null
    runCatching { socket?.close() }
    acts.shutdownNow()
  }

  public companion object {
    /** A world joined the pair's hub: a phone's world sends it what it bridges. */
    public const val HELLO: String = "hello"

    /** A world left the pair's hub (the hub says so): what it bridged goes. */
    public const val BYE: String = "bye"

    /** Every notification a phone's world bridges, replacing the last list. */
    public const val NOTIFICATIONS: String = "notifications"

    /** A person's act on a bridged notification, for the node that bridged it to do. */
    public const val ACT: String = "notificationAct"

    /** The bridging node's answer to [ACT]: `notificationAct`'s reply. */
    public const val ACT_RESULT: String = "notificationActResult"

    /** App → world: a watch app's `BridgingManager` config for its package's notifications. */
    public const val CONFIG: String = "bridgingConfig"

    private const val ACT_TIMEOUT_SECONDS = 30L
    private const val MAX_FRAME = 64 shl 20

    private fun JsonObject.string(name: String): String? =
      (this[name] as? JsonPrimitive)?.takeIf { it.isString }?.contentOrNull

    private fun JsonObject.flag(name: String): Boolean =
      (this[name] as? JsonPrimitive)?.booleanOrNull ?: false
  }
}
