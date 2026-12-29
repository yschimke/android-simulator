package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/** An app's test devices answering the app: what a rule may say, and when it fires. */
val SimulatorRespondersTest by testSuite {
  testFixture { SimulatorRespondersFixture() } asContextForEach
    {
      test("a heart-rate monitor answers a control-point write, and nothing else") {
        val engine = engine(hrm)
        val write =
          """{"event":"gatt","op":"write","address":"C0:FF:EE:00:00:01",
          "uuid":"00002a39-0000-1000-8000-00805f9b34fb","value":"01"}"""
        val firing = engine.onEvent(SimulatorDevice.PHONE, event(write)).single()
        assertEquals(200, firing.delayMs)
        assertEquals(SimulatorDevice.PHONE, firing.device)
        val sent = firing.decisions.single().command
        assertEquals("notify", (sent["op"] as JsonPrimitive).content)
        for (other in
          listOf(
            write.replace("\"01\"", "\"02\""),
            write.replace("2a39", "2a38"),
            write.replace("C0:FF:EE:00:00:01", "C0:FF:EE:00:00:02"),
            write.replace("\"write\"", "\"read\""),
            write.replace("\"gatt\"", "\"rfcomm\""),
            """{"event":"tap","x":1}""",
          )) {
          assertTrue(engine.onEvent(SimulatorDevice.PHONE, event(other)).isEmpty(), other)
        }
      }

      test("rules that apksim cannot play are known before a session") {
        fun lacks(rules: String) = engine(rules).lacks("aglose")
        val rfcomm =
          """[{"on": {"event": "rfcomm", "op": "write", "address": "00:11:22:33:44:55"},
             "send": [{"cmd": "bluetooth", "op": "rfcomm", "address": "00:11:22:33:44:55",
                       "value": "00"}]}]"""
        assertNull(lacks(rfcomm))
        assertEquals("`gatt` events", lacks(hrm))
        assertEquals(
          "`notify` in `bluetooth`",
          lacks(rfcomm.replace("\"rfcomm\", \"address\"", "\"notify\", \"address\"")),
        )
        assertEquals("`rfcomm` events", engine(rfcomm).lacks("another"))
      }

      test("headphones answer an AT command by prefix, on the device it came from") {
        val engine =
          engine(
            """[{"on": {"event": "rfcomm", "op": "write", "address": "00:11:22:33:44:55",
                    "uuid": "111E", "valuePrefix": {"text": "AT+BRSF"}},
             "send": [{"cmd": "bluetooth", "op": "rfcomm", "address": "00:11:22:33:44:55",
                       "value": {"text": "\r\n+BRSF: 0\r\n\r\nOK\r\n"}}]}]""",
          )
        val at =
          event(
            """{"event":"rfcomm","op":"write","address":"00:11:22:33:44:55","socket":3,
            "uuid":"0000111e-0000-1000-8000-00805f9b34fb",
            "value":"${"AT+BRSF=191\r".encodeToByteArray().joinToString("") { "%02x".format(it) }}"}""",
          )
        assertEquals(
          SimulatorDevice.WATCH,
          engine.onEvent(SimulatorDevice.WATCH, at).single().device,
        )
      }

      test("a rule for one device ignores the other's events") {
        val engine =
          engine(
            """[{"device": "watch", "on": {"event": "gatt"},
             "send": [{"cmd": "battery", "level": 5}]}]""",
          )
        assertTrue(engine.onEvent(SimulatorDevice.PHONE, event("""{"event":"gatt"}""")).isEmpty())
        assertEquals(1, engine.onEvent(SimulatorDevice.WATCH, event("""{"event":"gatt"}""")).size)
        val phoneOnly =
          parse(
            """[{"device": "watch", "on": {"event": "gatt"}, "send": [{"cmd": "battery", "level": 5}]}]""",
            SimulatorMode.PHONE.devices,
          )
        assertEquals(emptyList(), assertIs<SimulatorResponders.Parsed.Ok>(phoneOnly).rules)
      }

      test("once fires once, and two rules feeding each other stop at the rate limit") {
        val once =
          engine(
            """[{"once": true, "on": {"event": "gatt"}, "send": [{"cmd": "battery", "level": 5}]}]""",
          )
        assertEquals(1, once.onEvent(SimulatorDevice.PHONE, event("""{"event":"gatt"}""")).size)
        assertTrue(once.onEvent(SimulatorDevice.PHONE, event("""{"event":"gatt"}""")).isEmpty())

        val loop =
          engine("""[{"on": {"event": "gatt"}, "send": [{"cmd": "battery", "level": 5}]}]""")
        val fired =
          (1..200).sumOf { loop.onEvent(SimulatorDevice.PHONE, event("""{"event":"gatt"}""")).size }
        assertEquals(SimulatorResponders.MAX_FIRINGS, fired)
        now.addAndGet(SimulatorResponders.WINDOW_MILLIS)
        assertEquals(1, loop.onEvent(SimulatorDevice.PHONE, event("""{"event":"gatt"}""")).size)
      }

      test("what a responder may not say is refused when stored") {
        fun refused(json: String): String =
          assertNotNull(
            SimulatorResponders.problem(Json.parseToJsonElement(json) as JsonArray),
            json,
          )
        val send = """"send": [{"cmd": "battery", "level": 5}]"""
        assertTrue(
          "tap" in
            refused("""[{"on": {"event": "gatt"}, "send": [{"cmd": "tap", "x": 1, "y": 1}]}]"""),
        )
        assertTrue(
          "shell" in
            refused("""[{"on": {"event": "gatt"}, "send": [{"cmd": "shell", "args": "id"}]}]"""),
        )
        assertTrue("event" in refused("""[{"on": {"event": "frame"}, $send}]"""))
        assertTrue("delayMs" in refused("""[{"on": {"event": "gatt"}, "delayMs": 60000, $send}]"""))
        assertTrue(
          "names none" in
            refused(
              """[{"on": {"event": "gatt"}, "send": [{"cmd": "battery", "level": 5, "device": "watch"}]}]""",
            ),
        )
        assertTrue("1..8" in refused("""[{"on": {"event": "gatt"}, "send": []}]"""))
        assertTrue("script" in refused("""[{"on": {"event": "gatt", "script": "x"}, $send}]"""))
        assertTrue(
          "characteristic" in
            refused("""[{"on": {"event": "rfcomm", "characteristic": "2A37"}, $send}]"""),
        )
        assertTrue("bytes" in refused("""[{"on": {"event": "gatt", "value": "xyz"}, $send}]"""))
        // A step the policy refuses, here a battery level out of range.
        refused("""[{"on": {"event": "gatt"}, "send": [{"cmd": "battery", "level": 900}]}]""")
        val many = (1..33).joinToString(",", "[", "]") { """{"on": {"event": "gatt"}, $send}""" }
        assertTrue("32" in refused(many))
        assertNull(SimulatorResponders.problem(Json.parseToJsonElement(hrm) as JsonArray))
      }

      test("bytes in any form a command takes are one hex string") {
        assertEquals("4f4b", SimulatorResponders.hex(JsonPrimitive("4F4B")))
        assertEquals("4f4b", SimulatorResponders.hex(Json.parseToJsonElement("""{"text":"OK"}""")))
        assertEquals(
          "4f4b",
          SimulatorResponders.hex(Json.parseToJsonElement("""{"base64":"T0s="}""")),
        )
        assertEquals("4f4b", SimulatorResponders.hex(Json.parseToJsonElement("[79,75]")))
        assertNull(SimulatorResponders.hex(Json.parseToJsonElement("[256]")))
        assertEquals(
          "00002a37-0000-1000-8000-00805f9b34fb",
          SimulatorResponders.fullUuid("2A37"),
        )
      }

      test("valueOffset matches a command word past a header that changes with each write") {
        val engine =
          engine(
            """[{"on": {"event": "rfcomm", "op": "write", "address": "A4:C1:38:00:5A:02",
                    "valuePrefix": "0e000000", "valueOffset": 2},
             "send": [{"cmd": "bluetooth", "op": "rfcomm", "address": "A4:C1:38:00:5A:02",
                       "value": "a55a"}]}]""",
          )
        fun write(value: String) =
          event(
            """{"event":"rfcomm","op":"write","address":"A4:C1:38:00:5A:02","value":"$value"}""",
          )
        // Two writes of the same command, each with its own checksum in front, and a value after.
        assertEquals(1, engine.onEvent(SimulatorDevice.PHONE, write("12340e00000001")).size)
        assertEquals(1, engine.onEvent(SimulatorDevice.PHONE, write("abcd0e00000002")).size)
        // Another command, or a write too short to reach the offset, matches nothing.
        assertEquals(0, engine.onEvent(SimulatorDevice.PHONE, write("12342500000001")).size)
        assertEquals(0, engine.onEvent(SimulatorDevice.PHONE, write("1234")).size)
      }

      test("valueOffset needs bytes to compare and stays in range") {
        val rule = { on: String ->
          parse(
            """[{"on": {"event": "rfcomm", $on},
             "send": [{"cmd": "bluetooth", "op": "rfcommClose", "address": "A4:C1:38:00:5A:02"}]}]""",
          )
        }
        assertIs<SimulatorResponders.Parsed.Invalid>(rule(""""valueOffset": 4"""))
        assertIs<SimulatorResponders.Parsed.Invalid>(rule(""""value": "01", "valueOffset": 512"""))
        assertIs<SimulatorResponders.Parsed.Invalid>(rule(""""value": "01", "valueOffset": "4""""))
        assertIs<SimulatorResponders.Parsed.Ok>(rule(""""value": "01", "valueOffset": 511"""))
      }
    }
}

private class SimulatorRespondersFixture {
  val now = AtomicLong(0)

  fun parse(json: String, devices: List<SimulatorDevice> = SimulatorMode.PAIRED.devices) =
    SimulatorResponders.rules(Json.parseToJsonElement(json) as JsonArray, devices)

  fun engine(json: String, devices: List<SimulatorDevice> = SimulatorMode.PAIRED.devices) =
    SimulatorResponders.Engine(
      assertIs<SimulatorResponders.Parsed.Ok>(parse(json, devices)).rules,
      now::get,
    )

  fun event(json: String) = Json.parseToJsonElement(json) as JsonObject

  val hrm =
    """[{"on": {"event": "gatt", "op": "write", "address": "c0:ff:ee:00:00:01",
                "characteristic": "2A39", "value": "01"},
         "send": [{"cmd": "bluetooth", "op": "notify", "address": "C0:FF:EE:00:00:01",
                   "characteristic": "2A37", "value": "0050"}],
         "delayMs": 200}]"""
}
