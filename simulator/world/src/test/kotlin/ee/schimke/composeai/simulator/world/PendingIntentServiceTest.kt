package ee.schimke.composeai.simulator.world

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.DataLayerHub
import java.util.concurrent.CompletableFuture
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

/** [PendingIntentService]: the device's `PendingIntent` records, on the CLI's own hub. */
val PendingIntentServiceTest by testSuite {
  testFixture { PendingIntentServiceFixture().apply { setUp() } } closeWith
    {
      tearDown()
    } asContextForEach
    {
      test("a matching record is the same record with its intent replaced") {
        val first = record(intent("OPEN", extra = 1))
        // Intent.filterEquals ignores extras: the same record, now with the new extra.
        val again = record(intent("OPEN", extra = 2))
        assertEquals(first, again)
        assertEquals(
          JsonPrimitive(2),
          (records.record(first)!!.intents.single().jsonObject["extras"]!!.jsonObject["n"]
            as JsonArray)[1],
        )
        // Another action, another request code or another kind: another record.
        assertNotEquals(first, record(intent("CLOSE", extra = 1)))
        assertNotEquals(first, record(intent("OPEN", extra = 1), requestCode = 7))
        assertNotEquals(first, record(intent("OPEN", extra = 1), kind = "activity"))
      }

      test("an app records and cancels its own only") {
        val other =
          app.failure(
            World.SYSTEM,
            PendingIntentService.RECORD,
            body("com.example.other", intent("OPEN", extra = 1)),
          )
        assertEquals("$APP cannot record com.example.other's PendingIntents", other.message)
        assertEquals(BusError.EX_SECURITY, other.code)
        val id = record(intent("OPEN", extra = 1))
        app.request(World.SYSTEM, PendingIntentService.CANCEL, buildJsonObject { put("id", id) })
        assertNull(records.record(id))
        // A send of a cancelled record is refused, as PendingIntent.send throws.
        assertEquals(
          buildJsonObject { put("canceled", true) },
          app.request(World.SYSTEM, PendingIntentService.SEND, buildJsonObject { put("id", id) }),
        )
      }

      test("a send is run by its creator and a one shot record once") {
        val id = record(intent("OPEN", extra = 1), flags = PendingIntentService.FLAG_ONE_SHOT)
        val fillIn = buildJsonObject { put("data", "chat://ada") }
        val sent = CompletableFuture.supplyAsync {
          app.request(
            World.SYSTEM,
            PendingIntentService.SEND,
            buildJsonObject {
              put("id", id)
              put("code", 3)
              put("fillIn", fillIn)
            },
          )
        }
        // The world asks the process that recorded it, with the record and the sender's fill-in.
        val run = app.nextRequest(PendingIntentService.RUN)
        val body = run.getValue("body").jsonObject
        assertEquals(id, body.getValue("record").jsonObject.getValue("id").jsonPrimitive.long)
        assertEquals(fillIn, body["fillIn"])
        assertEquals(3, body.getValue("code").jsonPrimitive.long.toInt())
        app.reply(run, buildJsonObject { put("started", "broadcast") })
        assertEquals(
          buildJsonObject { put("started", "broadcast") },
          sent.get(5, TimeUnit.SECONDS),
        )
        // Consumed by its one send.
        assertNull(records.record(id))
      }
    }
}

private class PendingIntentServiceFixture {
  lateinit var hub: DataLayerHub

  lateinit var records: PendingIntentService

  lateinit var world: World

  lateinit var app: Node

  fun setUp() {
    hub = DataLayerHub().start()
    records = PendingIntentService()
    world = World(emptyList(), parts = listOf(records)).connect(hub.port.toString())
    awaitConnected(1)
    app = Node(hub.port, APP)
    awaitConnected(2)
  }

  fun tearDown() {
    app.close()
    world.close()
    hub.close()
  }

  fun record(
    intent: JsonObject,
    kind: String = "broadcast",
    requestCode: Int = 0,
    flags: Int = 0,
  ): Long =
    app
      .request(
        World.SYSTEM,
        PendingIntentService.RECORD,
        body(APP, intent, kind, requestCode, flags),
      )
      .getValue("id")
      .jsonPrimitive
      .long

  fun awaitConnected(count: Int) {
    val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
    while (hub.connected != count && System.nanoTime() < deadline) Thread.sleep(10)
    assertEquals(count, hub.connected)
  }
}

private const val APP = "com.example.chat"

private fun intent(action: String, extra: Int): JsonObject = buildJsonObject {
  put("action", "com.example.$action")
  put("package", APP)
  put(
    "extras",
    buildJsonObject {
      put(
        "n",
        buildJsonArray {
          add(JsonPrimitive("i"))
          add(JsonPrimitive(extra))
        },
      )
    },
  )
}

private fun body(
  pkg: String,
  intent: JsonObject,
  kind: String = "broadcast",
  requestCode: Int = 0,
  flags: Int = 0,
): JsonObject = buildJsonObject {
  put("package", pkg)
  put("kind", kind)
  put("requestCode", requestCode)
  put("flags", flags)
  put("intents", buildJsonArray { add(intent) })
}
