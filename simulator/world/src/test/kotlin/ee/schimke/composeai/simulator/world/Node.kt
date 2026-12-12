package ee.schimke.composeai.simulator.world

import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** An app's simulator as the bus sees it: its requests, and the calls made into its binders. */
internal class Node(port: Int, val address: String) : AutoCloseable {
  val life = "app-life"
  private val socket = Socket(InetAddress.getLoopbackAddress(), port)
  private val out = DataOutputStream(socket.getOutputStream())
  /**
   * Frames read and not yet taken, in order. More than one thread can wait at once (a test's
   * request on another thread while it answers the call that request makes into this node): each
   * takes the first frame that matches it, and leaves the rest for the others.
   */
  private val frames = ArrayList<JsonObject>()
  private val lock = ReentrantLock()
  private val arrived = lock.newCondition()
  private val nextId = AtomicLong(1)

  init {
    send(
      buildJsonObject {
        put("type", "hello")
        put("from", address)
        put("pid", ProcessHandle.current().pid())
        put("package", address)
      },
    )
    Thread(
        {
          val input = DataInputStream(socket.getInputStream())
          runCatching {
            while (true) {
              val bytes = ByteArray(input.readInt())
              input.readFully(bytes)
              val frame = Json.parseToJsonElement(bytes.decodeToString()).jsonObject
              lock.withLock {
                frames += frame
                arrived.signalAll()
              }
            }
          }
        },
        "test-node",
      )
      .apply {
        isDaemon = true
        start()
      }
  }

  /** Sends [op] to the world and does not wait for its answer. */
  fun sendRequest(op: String, body: JsonObject = JsonObject(emptyMap())) {
    send(
      buildJsonObject {
        put("type", "request")
        put("from", address)
        put("pid", ProcessHandle.current().pid())
        put("package", address)
        put("to", World.SYSTEM)
        put("id", nextId.getAndIncrement())
        put("op", op)
        put("body", body)
      },
    )
  }

  fun request(to: String, op: String, body: JsonObject): JsonObject {
    val id = nextId.getAndIncrement()
    send(
      buildJsonObject {
        put("type", "request")
        put("from", address)
        put("pid", ProcessHandle.current().pid())
        put("package", address)
        put("to", to)
        put("id", id)
        put("op", op)
        put("body", body)
      },
    )
    val reply = next {
      it.type == "reply" &&
        it.getValue("id").jsonPrimitive.long == id &&
        it["to"]?.jsonPrimitive?.content == address
    }
    (reply["error"] as? JsonObject)?.let { throw BusError.fromJson(it) }
    return reply.getValue("body").jsonObject
  }

  /** The error [op] to [to] fails with: it must fail. */
  fun failure(to: String, op: String, body: JsonObject): BusError =
    try {
      request(to, op, body)
      fail("$op to $to did not fail")
    } catch (e: BusError) {
      e
    }

  fun transact(target: BinderRef, code: Int, data: List<ParcelItem>): ParcelReader {
    val body =
      request(
        target.owner,
        World.TRANSACT,
        buildJsonObject {
          put("binder", target.id)
          put("life", target.life)
          put("code", code)
          put("flags", 0)
          put("items", ParcelItems.toJson(data))
        },
      )
    assertTrue(body.getValue("handled").jsonPrimitive.boolean)
    return ParcelReader(ParcelItems.fromJson(body.getValue("items").jsonArray))
  }

  /** The status of the next `onStatusChange` the world makes into [listener], oneway. */
  fun nextCallback(listener: BinderRef): Int {
    val call = next {
      it.type == "request" &&
        it.getValue("op").jsonPrimitive.content == World.TRANSACT &&
        it.getValue("body").jsonObject.getValue("binder").jsonPrimitive.long == listener.id
    }
    val body = call.getValue("body").jsonObject
    assertEquals(ThermalService.ON_STATUS_CHANGE, body.getValue("code").jsonPrimitive.int)
    assertEquals(World.FLAG_ONEWAY, body.getValue("flags").jsonPrimitive.int)
    assertEquals(listener.life, body.getValue("life").jsonPrimitive.content)
    val data = ParcelReader(ParcelItems.fromJson(body.getValue("items").jsonArray))
    data.enforceInterface(ThermalService.LISTENER_DESCRIPTOR)
    return data.readInt()
  }

  /** The next request of [op] made into this node: answer it with [reply]. */
  fun nextRequest(op: String): JsonObject = next {
    it.type == "request" &&
      it["to"]?.jsonPrimitive?.content == address &&
      it.getValue("op").jsonPrimitive.content == op
  }

  /** Answers [request], one [nextRequest] returned, with [body]. */
  fun reply(request: JsonObject, body: JsonObject) {
    send(
      buildJsonObject {
        put("type", "reply")
        put("from", address)
        put("to", request.getValue("from").jsonPrimitive.content)
        put("id", request.getValue("id").jsonPrimitive.long)
        put("body", body)
      },
    )
  }

  /** Answers [request], one [nextRequest] returned, with [error]: it failed. */
  fun replyError(request: JsonObject, error: JsonObject) {
    send(
      buildJsonObject {
        put("type", "reply")
        put("from", address)
        put("to", request.getValue("from").jsonPrimitive.content)
        put("id", request.getValue("id").jsonPrimitive.long)
        put("error", error)
      },
    )
  }

  /** The next broadcast of [event]. */
  fun nextBroadcast(event: String): JsonObject = next {
    it.type == "broadcast" && it["event"]?.jsonPrimitive?.content == event
  }

  /** The first frame read that [match]es, taken; waits up to five seconds for one. */
  private fun next(match: (JsonObject) -> Boolean): JsonObject = lock.withLock {
    var left = TimeUnit.SECONDS.toNanos(5)
    while (true) {
      val index = frames.indexOfFirst(match)
      if (index >= 0) return frames.removeAt(index)
      if (left <= 0) fail("no frame matched in 5s; unmatched: $frames")
      left = arrived.awaitNanos(left)
    }
    @Suppress("UNREACHABLE_CODE") error("unreachable")
  }

  private val JsonObject.type: String?
    get() = (this["type"] as? JsonPrimitive)?.content

  private fun send(frame: JsonObject) {
    val bytes = frame.toString().encodeToByteArray()
    synchronized(out) {
      out.writeInt(bytes.size)
      out.write(bytes)
      out.flush()
    }
  }

  override fun close() {
    runCatching { socket.close() }
  }
}
