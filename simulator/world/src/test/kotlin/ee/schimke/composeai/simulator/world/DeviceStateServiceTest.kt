package ee.schimke.composeai.simulator.world

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.DataLayerHub
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** [DeviceStateService]: the device's battery, networks and clock, on the CLI's own hub. */
val DeviceStateServiceTest by testSuite {
  testFixture { DeviceStateServiceFixture().apply { setUp() } } closeWith
    {
      tearDown()
    } asContextForEach
    {
      test("a part one app sets is the devices and every app hears it") {
        assertEquals(version(0), chat.request(World.SYSTEM, DeviceStateService.GET, EMPTY))

        val battery = buildJsonObject {
          put("level", 15)
          put("plugged", "none")
        }
        assertEquals(
          EMPTY,
          chat.request(
            World.SYSTEM,
            DeviceStateService.SET,
            buildJsonObject { put(DeviceStateService.BATTERY, battery) },
          ),
        )
        assertEquals(battery, state.part(DeviceStateService.BATTERY))
        assertNull(state.part(DeviceStateService.NETWORK))

        // Every app hears it, the one that set it too: each follows the world's order.
        for (app in listOf(chat, player)) {
          val changed = app.nextBroadcast(DeviceStateService.CHANGED).getValue("body").jsonObject
          assertEquals(battery, changed[DeviceStateService.BATTERY])
          assertEquals(JsonPrimitive("com.example.chat"), changed["by"])
          assertEquals(JsonPrimitive(1), changed[DeviceStateService.VERSION])
        }

        // A later part replaces it whole; the others stay.
        val network = buildJsonObject { put("mode", "cellular") }
        player.request(
          World.SYSTEM,
          DeviceStateService.SET,
          buildJsonObject { put(DeviceStateService.NETWORK, network) },
        )
        assertEquals(
          buildJsonObject {
            put(DeviceStateService.BATTERY, battery)
            put(DeviceStateService.NETWORK, network)
            put(DeviceStateService.VERSION, 2)
          },
          player.request(World.SYSTEM, DeviceStateService.GET, EMPTY),
        )
      }

      test("a set of no part or an unknown one is refused") {
        assertEquals(
          "a set names a part: battery, network, clock",
          chat.failure(World.SYSTEM, DeviceStateService.SET, EMPTY).message,
        )
        assertEquals(
          "no device state part volume",
          chat
            .failure(
              World.SYSTEM,
              DeviceStateService.SET,
              buildJsonObject { put("volume", buildJsonObject { put("level", 3) }) },
            )
            .message,
        )
        assertEquals(
          "clock is an object",
          chat
            .failure(
              World.SYSTEM,
              DeviceStateService.SET,
              buildJsonObject { put(DeviceStateService.CLOCK, 3) },
            )
            .message,
        )
        // Nothing of a refused set is kept.
        assertEquals(version(0), chat.request(World.SYSTEM, DeviceStateService.GET, EMPTY))
      }
    }
}

private class DeviceStateServiceFixture {
  lateinit var hub: DataLayerHub

  lateinit var state: DeviceStateService

  lateinit var world: World

  lateinit var chat: Node

  lateinit var player: Node

  fun setUp() {
    hub = DataLayerHub().start()
    state = DeviceStateService()
    world = World(emptyList(), parts = listOf(state)).connect(hub.port.toString())
    awaitConnected(1)
    chat = Node(hub.port, "com.example.chat")
    player = Node(hub.port, "com.example.player")
    awaitConnected(3)
  }

  fun tearDown() {
    chat.close()
    player.close()
    world.close()
    hub.close()
  }

  fun awaitConnected(count: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (hub.connected != count && System.nanoTime() < deadline) Thread.sleep(10)
    assertEquals(count, hub.connected)
  }
}

private val EMPTY = JsonObject(emptyMap())

private fun version(n: Int): JsonObject = buildJsonObject { put(DeviceStateService.VERSION, n) }
