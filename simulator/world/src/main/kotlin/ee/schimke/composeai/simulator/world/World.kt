package ee.schimke.composeai.simulator.world

import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.EOFException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.Socket
import java.net.StandardProtocolFamily
import java.net.UnixDomainSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.ByteChannel
import java.nio.channels.SocketChannel
import java.security.SecureRandom
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.add
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put

/**
 * A system service the [World] serves: what `system_server` holds on a device, here one object
 * every app on the simulated device shares. Its calls arrive as parcels of [ParcelItem]s, in the
 * interface's own transaction codes (the AIDL's methods, numbered from
 * [World.FIRST_CALL_TRANSACTION] in the order the interface declares them, for the API level the
 * simulator runs).
 */
public interface WorldService {
  /** Its name in `ServiceManager` (`Context.THERMAL_SERVICE`'s `"thermalservice"`). */
  public val name: String

  /** The AIDL interface's descriptor, its fully qualified name. */
  public val descriptor: String

  /**
   * Runs one call: reads its arguments from [data], writes its answer to [reply] (starting with
   * `writeNoException`), and says whether it knew [code]. A call that throws answers with the
   * exception, as a device's binder does.
   */
  public fun onTransact(
    code: Int,
    data: ParcelReader,
    reply: ParcelWriter,
    call: WorldCall,
  ): Boolean

  /** [world] serves this service from now on: the world it calls apps back through. */
  public fun onAttach(world: World) {}

  /** [address], an app or one of its processes, left the device: drop what it registered. */
  public fun onGone(address: String) {}
}

/**
 * Part of the world that answers bus ops of its own rather than binder calls: the system UI's
 * contract (`sim-sysui/1`, `docs/schema/sim-sysui.schema.json`), whose ops carry JSON a non-Android
 * peer can speak, where a [WorldService] carries an AIDL interface's parcels.
 */
public interface WorldOps {
  /** The bus ops it answers. */
  public val ops: Set<String>

  /**
   * Answers [op] from [call]'s sender with the reply's body. One that throws answers with an
   * `error` ([BusError.of]): a [BusError] it throws as it is.
   */
  public fun onRequest(op: String, body: JsonObject, call: WorldCall): JsonObject

  /** [world] serves these ops from now on. */
  public fun onAttach(world: World) {}

  /** [address], an app or one of its processes, left the device: drop what it gave. */
  public fun onGone(address: String) {}
}

/** Who made a call into a [WorldService], and the world it came through. */
public class WorldCall
@JvmOverloads
constructor(
  public val world: World,
  public val from: String,
  /** The package the request's envelope says [from] runs as (`pkg`), when it says. */
  public val pkg: String? = null,
)

/**
 * The device's world: the node on the device bus (`DataLayerHub`) that serves system services to
 * every app's simulator JVM, as `system_server` serves a device's processes. Each app installs the
 * services it is told of ([SERVICES]) into its `ServiceManager`, so the framework's own manager
 * code runs and its calls arrive here as binder transactions ([TRANSACT]), their parcels as
 * [ParcelItem]s. Binder objects an app passes in (a listener) are [BinderRef]s the world calls back
 * through the same bus.
 *
 * Frames are the bus's own: a big-endian length, then one JSON object (`hello`, `request`, `reply`,
 * `broadcast`, and the hub's `bye`).
 */
public class World
@JvmOverloads
constructor(
  services: List<WorldService>,
  /** Its address on the bus: `android`, the package `system_server` runs as. */
  public val address: String = SYSTEM,
  private val log: (String) -> Unit = {},
  /** The parts that answer ops of their own ([WorldOps]): the notification registry. */
  parts: List<WorldOps> = emptyList(),
) : Closeable {

  /** This run of the world: a [BinderRef] from an earlier one names a dead object. */
  public val life: String = java.lang.Long.toHexString(SecureRandom().nextLong())

  private val services: Map<Long, WorldService> =
    services.withIndex().associate { (index, service) -> index + 1L to service }

  private val calls: ExecutorService = Executors.newCachedThreadPool { runnable ->
    Thread(runnable, "world-binder").apply { isDaemon = true }
  }

  private val parts: Map<String, WorldOps> = buildMap {
    for (part in parts) {
      for (op in part.ops) {
        require(op !in RESERVED && put(op, part) == null) { "two answers for $op" }
      }
    }
  }

  init {
    for (service in services) service.onAttach(this)
    for (part in parts) part.onAttach(this)
  }

  /**
   * The requests each sender has in flight on [calls]: a sender's `bye` is handled once they are
   * done, so what it sent just before leaving cannot land after its parts forgot it.
   */
  private val running = ConcurrentHashMap<String, MutableSet<CompletableFuture<Unit>>>()

  /**
   * Each address whose leaving is still being handled (its earlier requests are finishing): a
   * process that joins again at that address has its requests run after its predecessor is
   * forgotten, so that cleanup cannot drop what the new one registers.
   */
  private val leaving = ConcurrentHashMap<String, CompletableFuture<Void>>()

  private val nextId = AtomicLong(1)
  private val waiting = ConcurrentHashMap<Long, Pending>()

  private class Pending(val to: String) {
    val future = CompletableFuture<JsonObject>()
  }

  @Volatile private var output: DataOutputStream? = null
  @Volatile private var channel: Closeable? = null

  /** The [BinderRef] apps reach [service] by. */
  public fun ref(service: WorldService): BinderRef =
    BinderRef(address, life, services.entries.first { it.value === service }.key)

  /**
   * Joins the bus at [hub]: the hub's loopback port, or the absolute path of its Unix socket (a
   * sandboxed device's way to it), as the simulators' `composeai.simulator.device.bus` names it.
   */
  public fun connect(hub: String): World {
    val (input, out, closeable) =
      if (hub.all(Char::isDigit)) {
        val socket = Socket(InetAddress.getLoopbackAddress(), hub.toInt())
        socket.tcpNoDelay = true
        Triple(socket.getInputStream(), socket.getOutputStream(), socket as Closeable)
      } else {
        val socket = SocketChannel.open(StandardProtocolFamily.UNIX)
        socket.connect(UnixDomainSocketAddress.of(hub))
        Triple(input(socket), output(socket), socket as Closeable)
      }
    return attach(input, out, closeable)
  }

  internal fun attach(input: InputStream, out: OutputStream, closeable: Closeable): World {
    channel = closeable
    output = DataOutputStream(BufferedOutputStream(out))
    send(hello(to = null))
    Thread({ read(DataInputStream(BufferedInputStream(input))) }, "world-bus").apply {
      isDaemon = true
      start()
    }
    return this
  }

  /**
   * Calls [target], a binder an app passed in, with [data]: the reply's items, or none for a
   * [FLAG_ONEWAY] call, which does not wait for one.
   */
  public fun transact(
    target: BinderRef,
    code: Int,
    data: List<ParcelItem>,
    flags: Int = 0,
  ): CompletableFuture<List<ParcelItem>> {
    val body = buildJsonObject {
      put("binder", target.id)
      put("life", target.life)
      put("code", code)
      put("flags", flags)
      put("items", ParcelItems.toJson(data))
    }
    val answer = request(target.owner, TRANSACT, body)
    if (flags and FLAG_ONEWAY != 0) return CompletableFuture.completedFuture(emptyList())
    return answer.thenApply { reply ->
      reply["items"]?.jsonArray?.let(ParcelItems::fromJson) ?: emptyList()
    }
  }

  /**
   * Sends [op] to [to], an app on the bus: the future completes with the reply's body, or fails
   * with a [BusError]: the reply's `error`, or [BusError.DEAD_OBJECT] when [to] leaves before
   * answering.
   */
  public fun request(to: String, op: String, body: JsonObject): CompletableFuture<JsonObject> {
    val id = nextId.getAndIncrement()
    val pending = Pending(to)
    waiting[id] = pending
    send(
      buildJsonObject {
        put("type", "request")
        put("from", address)
        put("pid", PID)
        put("package", address)
        put("to", to)
        put("id", id)
        put("op", op)
        put("body", body)
      },
    )
    return pending.future
  }

  /** Tells every app on the bus [event], as `system_server` sends a broadcast: no answer. */
  public fun broadcast(event: String, body: JsonObject) {
    send(
      buildJsonObject {
        put("type", "broadcast")
        put("from", address)
        put("event", event)
        put("body", body)
      },
    )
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
        receive(frame)
      }
    } catch (_: EOFException) {
      // The hub closed.
    } catch (e: IOException) {
      if (output != null) log("world: bus: $e")
    } finally {
      for (pending in waiting.values) pending.future.completeExceptionally(
        BusError.gone("bus closed"),
      )
      waiting.clear()
    }
  }

  /** The world's hello: to every node as it joins, or [to] one that just joined. */
  private fun hello(to: String?): JsonObject = buildJsonObject {
    put("type", "hello")
    put("from", address)
    put("package", address)
    put("pid", PID)
    put("speaks", buildJsonArray { add(PROTOCOL) })
    if (to != null) put("to", to)
  }

  /** The nodes this world has answered the hello of, until they leave. */
  private val greeted: MutableSet<String> = ConcurrentHashMap.newKeySet()

  private fun receive(frame: JsonObject) {
    fun field(name: String) = (frame[name] as? JsonPrimitive)?.contentOrNull
    when (field("type")) {
      // A node that just joined hears the world's hello back: what the world speaks.
      "hello" -> {
        val from = field("from") ?: return
        if (frame["to"] == null && from != address && greeted.add(from)) send(hello(to = from))
      }
      "bye" -> {
        val gone = field("from") ?: return
        greeted -= gone
        for ((id, pending) in waiting) {
          if (pending.to == gone && waiting.remove(id) != null) {
            pending.future.completeExceptionally(BusError.gone("$gone is gone"))
          }
        }
        val before = running[gone]?.toTypedArray() ?: emptyArray()
        val cleanup = CompletableFuture<Void>()
        leaving.merge(gone, cleanup) { earlier, next -> CompletableFuture.allOf(earlier, next) }
        CompletableFuture.allOf(*before).whenComplete { _, _ ->
          try {
            forget(gone)
          } finally {
            cleanup.complete(null)
            leaving.computeIfPresent(gone) { _, gate -> gate.takeUnless { it.isDone } }
          }
        }
      }
      "reply" -> {
        if (field("to") != address) return
        val id = (frame["id"] as? JsonPrimitive)?.longOrNull ?: return
        val pending = waiting.remove(id) ?: return
        val error = frame["error"] as? JsonObject
        if (error != null) {
          pending.future.completeExceptionally(BusError.fromJson(error))
        } else {
          pending.future.complete(frame["body"]?.jsonObject ?: JsonObject(emptyMap()))
        }
      }
      "request" -> {
        if (field("to") != address) return
        val from = field("from") ?: return
        val id = (frame["id"] as? JsonPrimitive)?.longOrNull ?: return
        val op = field("op") ?: return
        val pkg = field("package")
        val body = frame["body"]?.jsonObject ?: JsonObject(emptyMap())
        // Off the reader, as a device's binder threads run calls: a service may call back into the
        // app that called it, and that answer comes in on this reader.
        val done = CompletableFuture<Unit>()
        val inFlight = running.computeIfAbsent(from) { ConcurrentHashMap.newKeySet() }
        inFlight += done
        val task = Runnable {
          try {
            val answer = runCatching { answer(from, pkg, op, body) }
            send(
              buildJsonObject {
                put("type", "reply")
                put("from", address)
                put("to", from)
                put("id", id)
                answer.fold(
                  { put("body", it) },
                  { put("error", BusError.of(it).toJson()) },
                )
              },
            )
          } finally {
            inFlight -= done
            done.complete(Unit)
          }
        }
        val gate = leaving[from]
        if (gate == null) {
          calls.execute(task)
        } else {
          gate.whenComplete { _, _ -> runCatching { calls.execute(task) } }
        }
      }
    }
  }

  /** [gone] left the bus: each service and part drops what it registered. */
  private fun forget(gone: String) {
    for (service in services.values) {
      runCatching { service.onGone(gone) }.onFailure { log("world: ${service.name}: $it") }
    }
    for (part in parts.values.distinct()) {
      runCatching { part.onGone(gone) }
        .onFailure { log("world: ${part.javaClass.simpleName}: $it") }
    }
  }

  private fun answer(from: String, pkg: String?, op: String, body: JsonObject): JsonObject =
    when (op) {
      PING -> JsonObject(emptyMap())
      SERVICES ->
        buildJsonObject {
          put("protocol", PROTOCOL)
          put(
            "services",
            buildJsonArray {
              for ((id, service) in services) {
                add(
                  buildJsonObject {
                    put("name", service.name)
                    put("descriptor", service.descriptor)
                    put("binder", BinderRef(address, life, id).toJson())
                  },
                )
              }
            },
          )
        }
      TRANSACT -> transacted(from, body)
      else ->
        parts[op]?.onRequest(op, body, WorldCall(this, from, pkg))
          ?: throw BusError.noOp("$address has no op $op")
    }

  private fun transacted(from: String, body: JsonObject): JsonObject {
    val id = body.getValue("binder").jsonPrimitive.long
    val service =
      services[id].takeIf { (body["life"] as? JsonPrimitive)?.contentOrNull == life }
        ?: throw BusError.gone("no binder $id")
    val code = body.getValue("code").jsonPrimitive.int
    val data = ParcelReader(ParcelItems.fromJson(body["items"]?.jsonArray ?: buildJsonArray {}))
    val reply = ParcelWriter()
    val handled =
      try {
        service.onTransact(code, data, reply, WorldCall(this, from))
      } catch (e: Exception) {
        // As `Binder.execTransact`: the exception is the reply.
        reply.clear()
        reply.writeException(ParcelWriter.codeOf(e), e.message)
        true
      }
    return buildJsonObject {
      put("handled", handled)
      put("items", ParcelItems.toJson(reply.items))
    }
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
        log("world: send: $e")
      }
    }
  }

  override fun close() {
    output = null
    runCatching { channel?.close() }
    calls.shutdownNow()
  }

  public companion object {
    /** The world's address: the package `system_server` runs as. */
    public const val SYSTEM: String = "android"

    /** What the world speaks: parcels as [ParcelItem]s over the device bus. */
    public const val PROTOCOL: String = "binder-wire/1"

    /** The bus op that lists the world's services. */
    public const val SERVICES: String = "worldServices"

    /** The bus op of a binder call, the same one apps make into each other's binders. */
    public const val TRANSACT: String = "binderTransact"

    /** The bus op a node answers to say it is running. */
    public const val PING: String = "ping"

    /** This JVM's process id: the world's `Binder.getCallingPid` in the apps it calls. */
    private val PID: Long = ProcessHandle.current().pid()

    public const val FIRST_CALL_TRANSACTION: Int = 1
    public const val FLAG_ONEWAY: Int = 1

    private const val MAX_FRAME = 16 shl 20

    /** The ops the world answers itself. */
    private val RESERVED = setOf(PING, SERVICES, TRANSACT)
  }
}

/**
 * A channel's reads and writes as streams that block independently. `Channels.newInputStream` and
 * `newOutputStream` share the channel's blocking lock, so a reader waiting for the next frame would
 * hold up every reply and callback (the hub's `ChannelStreams` does the same).
 */
private fun input(channel: ByteChannel): InputStream =
  object : InputStream() {
    override fun read(): Int {
      val one = ByteArray(1)
      return if (read(one, 0, 1) < 0) -1 else one[0].toInt() and 0xFF
    }

    override fun read(b: ByteArray, off: Int, len: Int): Int =
      if (len == 0) 0 else channel.read(ByteBuffer.wrap(b, off, len))
  }

private fun output(channel: ByteChannel): OutputStream =
  object : OutputStream() {
    override fun write(b: Int) = write(byteArrayOf(b.toByte()), 0, 1)

    override fun write(b: ByteArray, off: Int, len: Int) {
      val buffer = ByteBuffer.wrap(b, off, len)
      while (buffer.hasRemaining()) channel.write(buffer)
    }
  }
