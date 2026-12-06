package ee.schimke.composeai.simulator.world

import ee.schimke.composeai.simulator.launch.DataLayerHub
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.InetAddress
import java.net.Socket
import java.nio.file.Files
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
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

/**
 * [World] on the CLI's own [DataLayerHub], driven by a node that speaks the bus's frames as an
 * app's simulator does: the services it lists, a call into one, a callback into the app, and an app
 * that leaves.
 */
class WorldTest {
  private lateinit var hub: DataLayerHub
  private lateinit var thermal: ThermalService
  private lateinit var world: World
  private lateinit var app: Node

  @BeforeTest
  fun setUp() {
    hub = DataLayerHub().start()
    thermal = ThermalService()
    world = World(listOf(thermal)).connect(hub.port.toString())
    app = Node(hub.port, "com.example.app")
    awaitConnected(2)
  }

  @AfterTest
  fun tearDown() {
    app.close()
    world.close()
    hub.close()
  }

  @Test
  fun listsItsServicesWithTheirBinders() {
    val answer = app.request(World.SYSTEM, World.SERVICES, JsonObject(emptyMap()))
    assertEquals(World.PROTOCOL, answer.getValue("protocol").jsonPrimitive.content)
    val service = answer.getValue("services").jsonArray.single().jsonObject
    assertEquals("thermalservice", service.getValue("name").jsonPrimitive.content)
    assertEquals(ThermalService.DESCRIPTOR, service.getValue("descriptor").jsonPrimitive.content)
    assertEquals(world.ref(thermal), BinderRef.fromJson(service.getValue("binder").jsonObject))
  }

  @Test
  fun answersACallInItsServicesTransactionCodes() {
    thermal.setStatus(ThermalService.STATUS_SEVERE)
    val reply =
      app.transact(
        world.ref(thermal),
        ThermalService.GET_CURRENT_THERMAL_STATUS,
        ParcelWriter().writeInterfaceToken(ThermalService.DESCRIPTOR).items,
      )
    assertEquals(0, reply.readInt()) // no exception
    assertEquals(ThermalService.STATUS_SEVERE, reply.readInt())
  }

  @Test
  fun aNaNHeadroomCrosses() {
    val reply =
      app.transact(
        world.ref(thermal),
        ThermalService.GET_THERMAL_HEADROOM,
        ParcelWriter().writeInterfaceToken(ThermalService.DESCRIPTOR).writeInt(10).items,
      )
    assertEquals(0, reply.readInt())
    assertTrue(reply.readFloat().isNaN())
  }

  @Test
  fun aListenerHearsTheStatusAtOnceAndOnEachChange() {
    val listener = BinderRef(app.address, app.life, 42)
    val reply =
      app.transact(
        world.ref(thermal),
        ThermalService.REGISTER_THERMAL_STATUS_LISTENER,
        ParcelWriter()
          .writeInterfaceToken(ThermalService.DESCRIPTOR)
          .writeStrongBinder(listener)
          .items,
      )
    assertEquals(0, reply.readInt())
    assertTrue(reply.readBoolean())
    assertEquals(ThermalService.STATUS_NONE, app.nextCallback(listener))

    thermal.setStatus(ThermalService.STATUS_CRITICAL)
    assertEquals(ThermalService.STATUS_CRITICAL, app.nextCallback(listener))
  }

  @Test
  fun anAppThatLeavesLosesItsListeners() {
    val listener = BinderRef(app.address, app.life, 7)
    app.transact(
      world.ref(thermal),
      ThermalService.REGISTER_THERMAL_STATUS_LISTENER,
      ParcelWriter()
        .writeInterfaceToken(ThermalService.DESCRIPTOR)
        .writeStrongBinder(listener)
        .items,
    )
    assertEquals(listOf(listener), thermal.statusListeners)
    app.close()
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (thermal.statusListeners.isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(10)
    assertEquals(emptyList(), thermal.statusListeners)
  }

  @Test
  fun aCallToTheWrongInterfaceAnswersASecurityException() {
    val reply =
      app.transact(
        world.ref(thermal),
        ThermalService.GET_CURRENT_THERMAL_STATUS,
        ParcelWriter().writeInterfaceToken("android.os.IPowerManager").items,
      )
    assertEquals(ParcelWriter.EX_SECURITY, reply.readInt())
    assertTrue(reply.readString()!!.contains("android.os.IPowerManager"))
  }

  @Test
  fun anUnknownCodeAnswersUnsupported() {
    val reply =
      app.transact(
        world.ref(thermal),
        99,
        ParcelWriter().writeInterfaceToken(ThermalService.DESCRIPTOR).items,
      )
    assertEquals(ParcelWriter.EX_UNSUPPORTED_OPERATION, reply.readInt())
  }

  @Test
  fun aBinderFromAnEarlierLifeIsDead() {
    val stale = world.ref(thermal).copy(life = "0")
    val answer =
      app.request(
        World.SYSTEM,
        World.TRANSACT,
        buildJsonObject {
          put("binder", stale.id)
          put("life", stale.life)
          put("code", ThermalService.GET_CURRENT_THERMAL_STATUS)
          put("items", ParcelItems.toJson(emptyList()))
        },
      )
    assertEquals("no binder ${stale.id}", answer.getValue("busError").jsonPrimitive.content)
  }

  @Test
  fun answersOverTheHubsUnixSocket() {
    // A sandboxed device's way to the hub. The world's reader waits for frames while its workers
    // write replies, so the two directions must not share a lock.
    val dir = Files.createTempDirectory("world")
    val unixHub = DataLayerHub().start().listenOn(dir.resolve("bus").toFile())
    val service = ThermalService()
    val unixWorld = World(listOf(service)).connect(unixHub.address)
    val unixApp = Node(unixHub.port, "com.example.unix")
    try {
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (unixHub.connected < 2 && System.nanoTime() < deadline) Thread.sleep(10)
      repeat(3) {
        val reply =
          unixApp.transact(
            unixWorld.ref(service),
            ThermalService.GET_CURRENT_THERMAL_STATUS,
            ParcelWriter().writeInterfaceToken(ThermalService.DESCRIPTOR).items,
          )
        assertEquals(0, reply.readInt())
        assertEquals(ThermalService.STATUS_NONE, reply.readInt())
      }
    } finally {
      unixApp.close()
      unixWorld.close()
      unixHub.close()
      dir.toFile().deleteRecursively()
    }
  }

  private fun awaitConnected(count: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (hub.connected < count && System.nanoTime() < deadline) Thread.sleep(10)
    assertEquals(count, hub.connected)
  }

  /** An app's simulator as the bus sees it: its requests, and the calls made into its binders. */
  private class Node(port: Int, val address: String) : AutoCloseable {
    val life = "app-life"
    private val socket = Socket(InetAddress.getLoopbackAddress(), port)
    private val out = DataOutputStream(socket.getOutputStream())
    private val frames = LinkedBlockingQueue<JsonObject>()
    private var nextId = 1L

    init {
      send(
        buildJsonObject {
          put("type", "hello")
          put("from", address)
          put("pkg", address)
        },
      )
      Thread(
          {
            val input = DataInputStream(socket.getInputStream())
            runCatching {
              while (true) {
                val bytes = ByteArray(input.readInt())
                input.readFully(bytes)
                frames.put(Json.parseToJsonElement(bytes.decodeToString()).jsonObject)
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

    fun request(to: String, op: String, body: JsonObject): JsonObject {
      val id = nextId++
      send(
        buildJsonObject {
          put("type", "request")
          put("from", address)
          put("to", to)
          put("id", id)
          put("op", op)
          put("body", body)
        },
      )
      val reply = next { it.type == "reply" && it.getValue("id").jsonPrimitive.long == id }
      return reply.getValue("body").jsonObject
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

    /** Frames read while waiting for another, in order: the next wait sees them first. */
    private val unmatched = ArrayList<JsonObject>()

    private fun next(match: (JsonObject) -> Boolean): JsonObject {
      unmatched.firstOrNull(match)?.let {
        unmatched.remove(it)
        return it
      }
      val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
      while (true) {
        val left = deadline - System.nanoTime()
        val frame = assertNotNull(frames.poll(left.coerceAtLeast(0), TimeUnit.NANOSECONDS))
        if (match(frame)) return frame
        unmatched += frame
      }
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
}
