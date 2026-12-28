package ee.schimke.composeai.simulator.world

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.DataLayerHub
import java.nio.file.Files
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * [World] on the CLI's own [DataLayerHub], driven by a node that speaks the bus's frames as an
 * app's simulator does: the services it lists, a call into one, a callback into the app, and an app
 * that leaves.
 */
val WorldTest by testSuite {
  testFixture { WorldFixture().apply { setUp() } } closeWith
    {
      tearDown()
    } asContextForEach
    {
      test("lists its services with their binders") {
        val answer = app.request(World.SYSTEM, World.SERVICES, JsonObject(emptyMap()))
        assertEquals(World.PROTOCOL, answer.getValue("protocol").jsonPrimitive.content)
        val service = answer.getValue("services").jsonArray.single().jsonObject
        assertEquals("thermalservice", service.getValue("name").jsonPrimitive.content)
        assertEquals(
          ThermalService.DESCRIPTOR,
          service.getValue("descriptor").jsonPrimitive.content,
        )
        assertEquals(world.ref(thermal), BinderRef.fromJson(service.getValue("binder").jsonObject))
      }

      test("answers a call in its services transaction codes") {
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

      test("a na n headroom crosses") {
        val reply =
          app.transact(
            world.ref(thermal),
            ThermalService.GET_THERMAL_HEADROOM,
            ParcelWriter().writeInterfaceToken(ThermalService.DESCRIPTOR).writeInt(10).items,
          )
        assertEquals(0, reply.readInt())
        assertTrue(reply.readFloat().isNaN())
      }

      test("a listener hears the status at once and on each change") {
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

      test("an app that leaves loses its listeners") {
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
        while (thermal.statusListeners.isNotEmpty() && System.nanoTime() < deadline) Thread.sleep(
          10,
        )
        assertEquals(emptyList(), thermal.statusListeners)
      }

      test("a call to the wrong interface answers a security exception") {
        val reply =
          app.transact(
            world.ref(thermal),
            ThermalService.GET_CURRENT_THERMAL_STATUS,
            ParcelWriter().writeInterfaceToken("android.os.IPowerManager").items,
          )
        assertEquals(ParcelWriter.EX_SECURITY, reply.readInt())
        assertTrue(reply.readString()!!.contains("android.os.IPowerManager"))
      }

      test("an unknown code answers unsupported") {
        val reply =
          app.transact(
            world.ref(thermal),
            99,
            ParcelWriter().writeInterfaceToken(ThermalService.DESCRIPTOR).items,
          )
        assertEquals(ParcelWriter.EX_UNSUPPORTED_OPERATION, reply.readInt())
      }

      test("a binder from an earlier life is dead") {
        val stale = world.ref(thermal).copy(life = "0")
        val answer =
          app.failure(
            World.SYSTEM,
            World.TRANSACT,
            buildJsonObject {
              put("binder", stale.id)
              put("life", stale.life)
              put("code", ThermalService.GET_CURRENT_THERMAL_STATUS)
              put("items", ParcelItems.toJson(emptyList()))
            },
          )
        assertEquals("no binder ${stale.id}", answer.message)
        assertEquals(BusError.DEAD_OBJECT, answer.code)
      }

      test("answers over the hubs unix socket") {
        // A sandboxed device's way to the hub. The world's reader waits for frames while its
        // workers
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

      test("a senders leaving waits for the requests it sent before") {
        // The world runs requests on threads of its own but reads `bye` on its reader: an app that
        // posts and exits at once must not be forgotten before its post lands.
        val entered = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val slow =
          object : WorldOps {
            override val ops = setOf("slow")

            override fun onRequest(op: String, body: JsonObject, call: WorldCall): JsonObject {
              entered.countDown()
              release.await(5, TimeUnit.SECONDS)
              events += "request from ${call.from}"
              return JsonObject(emptyMap())
            }

            override fun onGone(address: String) {
              events += "gone $address"
            }
          }
        val hub = DataLayerHub().start()
        val world = World(emptyList(), parts = listOf(slow)).connect(hub.port.toString())
        val leaving = Node(hub.port, "com.example.leaving")
        try {
          val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
          while (hub.connected < 2 && System.nanoTime() < deadline) Thread.sleep(10)
          leaving.sendRequest("slow")
          assertTrue(entered.await(5, TimeUnit.SECONDS))
          leaving.close()
          Thread.sleep(200) // the hub's bye reaches the world while the request still runs
          assertEquals(emptyList(), events.toList())
          release.countDown()
          val done = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
          while (events.size < 2 && System.nanoTime() < done) Thread.sleep(10)
          assertEquals(
            listOf("request from com.example.leaving", "gone com.example.leaving"),
            events,
          )
        } finally {
          release.countDown()
          world.close()
          hub.close()
        }
      }

      test("a process that joins again is not forgotten with its predecessor") {
        // A restarted process can join at its old address while the world still finishes the old
        // one's
        // requests: what the new one registers must outlive the old one's cleanup.
        val release = java.util.concurrent.CountDownLatch(1)
        val entered = java.util.concurrent.CountDownLatch(1)
        val registered = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        val events = java.util.concurrent.CopyOnWriteArrayList<String>()
        val part =
          object : WorldOps {
            override val ops = setOf("slow", "register")

            override fun onRequest(op: String, body: JsonObject, call: WorldCall): JsonObject {
              if (op == "slow") {
                entered.countDown()
                release.await(5, TimeUnit.SECONDS)
              } else {
                registered += call.from
              }
              events += op
              return JsonObject(emptyMap())
            }

            override fun onGone(address: String) {
              registered -= address
              events += "gone"
            }
          }
        val hub = DataLayerHub().start()
        val world = World(emptyList(), parts = listOf(part)).connect(hub.port.toString())
        val old = Node(hub.port, "com.example.restarted")
        var again: Node? = null
        try {
          val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
          while (hub.connected < 2 && System.nanoTime() < deadline) Thread.sleep(10)
          old.sendRequest("slow")
          assertTrue(entered.await(5, TimeUnit.SECONDS))
          old.close()
          while (hub.connected > 1 && System.nanoTime() < deadline) Thread.sleep(10)
          again = Node(hub.port, "com.example.restarted")
          while (hub.connected < 2 && System.nanoTime() < deadline) Thread.sleep(10)
          again.sendRequest("register")
          Thread.sleep(200) // the new process's request waits for its predecessor to be forgotten
          assertEquals(emptyList(), events.toList())
          release.countDown()
          val done = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
          while (events.size < 3 && System.nanoTime() < done) Thread.sleep(10)
          assertEquals(listOf("slow", "gone", "register"), events)
          assertEquals(setOf("com.example.restarted"), registered.toSet())
        } finally {
          release.countDown()
          again?.close()
          world.close()
          hub.close()
        }
      }
    }
}

private class WorldFixture {
  lateinit var hub: DataLayerHub

  lateinit var thermal: ThermalService

  lateinit var world: World

  lateinit var app: Node

  fun setUp() {
    hub = DataLayerHub().start()
    thermal = ThermalService()
    world = World(listOf(thermal)).connect(hub.port.toString())
    app = Node(hub.port, "com.example.app")
    awaitConnected(2)
  }

  fun tearDown() {
    app.close()
    world.close()
    hub.close()
  }

  fun awaitConnected(count: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (hub.connected < count && System.nanoTime() < deadline) Thread.sleep(10)
    assertEquals(count, hub.connected)
  }
}
