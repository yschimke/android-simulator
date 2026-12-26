package ee.schimke.composeai.simulator.service

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.service.SimulatorControlPolicy.Decision
import ee.schimke.composeai.simulator.service.SimulatorControlPolicy.Tier
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** Test devices and data: what a fixture may set up, and how it is checked. */
val SimulatorFixtureTest by testSuite {
  testFixture { SimulatorFixtureFixture() } asContextForEach
    {
      test("bluetooth devices are an operator's to put in range, with their GATT server") {
        for (args in listOf(headphones, heartRate)) {
          val message = json(args.replace("{\"op\"", "{\"cmd\":\"bluetooth\",\"op\""))
          val allowed =
            assertIs<Decision.Allowed>(
              SimulatorControlPolicy.check(message, listOf(SimulatorDevice.PHONE), Tier.OPERATOR),
            )
          assertEquals(message.keys - "cmd", allowed.command.keys - "cmd", "nothing dropped")
          assertIs<Decision.Refused>(
            SimulatorControlPolicy.check(message, listOf(SimulatorDevice.PHONE), Tier.VIEWER),
          )
        }
      }

      test("a bluetooth step with a bad value is refused whole") {
        for (bad in
          listOf(
            """{"cmd":"bluetooth","op":"connect","address":"not-an-address"}""",
            """{"cmd":"bluetooth","op":"advertise","serviceUuids":["../etc"]}""",
            """{"cmd":"bluetooth","op":"notify","value":"0g"}""",
            """{"cmd":"bluetooth","op":"notify","value":[256]}""",
            """{"cmd":"bluetooth","op":"notify","value":{"text":"a","base64":"YQ=="}}""",
            """{"cmd":"bluetooth","op":"advertise","manufacturerData":{"acme":"00"}}""",
            """{"cmd":"bluetooth","op":"connect","profiles":["spp"]}""",
            """{"cmd":"bluetooth","op":"shell"}""",
          )) {
          assertIs<Decision.Refused>(
            SimulatorControlPolicy.check(json(bad), listOf(SimulatorDevice.PHONE), Tier.OPERATOR),
            bad,
          )
        }
      }

      test("a fixture's steps run on each device, shared sections first, then its own") {
        val fixture =
          json(
            """{"battery":{"level":9},"bluetooth":[$headphones,$heartRate],
            "devices":{"watch":{"battery":{"level":15}}}}""",
          )
        val phone =
          assertIs<SimulatorFixture.Parsed.Ok>(
              SimulatorFixture.steps(fixture, SimulatorMode.PHONE.devices),
            )
            .steps
        assertEquals(listOf("battery", "bluetooth", "bluetooth"), phone.map { it.decision.cmd })
        assertTrue(phone.all { it.device == SimulatorDevice.PHONE })

        val paired =
          assertIs<SimulatorFixture.Parsed.Ok>(
              SimulatorFixture.steps(fixture, SimulatorMode.PAIRED.devices),
            )
            .steps
        assertEquals(
          listOf(
            "phone/battery",
            "phone/bluetooth",
            "phone/bluetooth",
            "watch/battery",
            "watch/bluetooth",
            "watch/bluetooth",
            "watch/battery",
          ),
          paired.map { "${it.device.id}/${it.decision.cmd}" },
        )
        assertEquals(
          "15",
          paired.last().decision.command["level"]!!.jsonPrimitive.content.substringBefore('.'),
        )
        assertNull(SimulatorFixture.problem(fixture))
      }

      test("a fixture holds device state only, checked as the operator's commands") {
        for ((fixture, why) in
          listOf(
            """{"tap":{"x":1,"y":1}}""" to "not a fixture command",
            """{"startActivity":{"intent":{"action":"VIEW"}}}""" to "not a fixture command",
            """{"battery":{"level":101}}""" to "bad value",
            """{"battery":"low"}""" to "an object or a list",
            """{"battery":{"level":9,"device":"watch"}}""" to "under \"devices\"",
            """{"devices":{"tablet":{}}}""" to "no device \"tablet\"",
            """{"devices":[]}""" to "an object of device ids",
          )) {
          val problem = SimulatorFixture.problem(json(fixture))
          assertTrue(problem != null && why in problem, "$fixture: $problem")
        }
        val many = (1..40).joinToString(",") { """{"level":$it}""" }
        assertTrue(
          SimulatorFixture.problem(json("""{"battery":[$many]}"""))!!.contains("at most"),
          "a paired check counts both devices' steps",
        )
      }

      test("an app's config carries its fixture, refused when it is not one") {
        val good = SimulatorAppConfig(fixture = json("""{"bluetooth":$headphones}"""))
        assertNull(good.problem())
        val bad = SimulatorAppConfig(fixture = json("""{"tap":{"x":1,"y":1}}"""))
        assertTrue(bad.problem()!!.startsWith("fixture: "), bad.problem())
      }

      test("the on-device model is set before the app starts, once for the session") {
        val fixture = json("""{"battery":{"level":9},"genai":$canned}""")
        val parsed =
          assertIs<SimulatorFixture.Parsed.Ok>(
            SimulatorFixture.steps(fixture, SimulatorMode.PAIRED.devices),
          )
        assertEquals(listOf("battery", "battery"), parsed.steps.map { it.decision.cmd })
        assertEquals(json("""{"genai":$canned}"""), parsed.launchState)
        assertNull(
          assertIs<SimulatorFixture.Parsed.Ok>(
              SimulatorFixture.steps(
                json("""{"battery":{"level":9}}"""),
                SimulatorMode.PHONE.devices,
              ),
            )
            .launchState,
        )
      }

      test("a fixture's on-device model never names a server") {
        for ((fixture, why) in
          listOf(
            """{"genai":{"endpoint":"http://169.254.169.254/v1","model":"m"}}""" to "SIM_GENAI_URL",
            """{"genai":{"op":"respond","promptId":1,"text":"a"}}""" to "no \"op\"",
            """{"genai":[{"status":"available"}]}""" to "is an object",
            """{"genai":{"status":"maybe"}}""" to "genai",
            """{"devices":{"phone":{"genai":{"status":"available"}}}}""" to "whole session",
          )) {
          val problem = SimulatorFixture.problem(json(fixture))
          assertTrue(problem != null && why in problem, "$fixture: $problem")
        }
        val message =
          json("""{"cmd":"genai","status":"available","endpoint":"http://127.0.0.1/v1"}""")
        val allowed =
          assertIs<Decision.Allowed>(
            SimulatorControlPolicy.check(message, listOf(SimulatorDevice.PHONE), Tier.OPERATOR),
          )
        assertTrue("endpoint" !in allowed.command, "dropped from a command")
        assertIs<Decision.Refused>(
          SimulatorControlPolicy.check(message, listOf(SimulatorDevice.PHONE), Tier.VIEWER),
        )
      }
    }
}

private class SimulatorFixtureFixture {
  fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

  val headphones =
    """{"op":"connect","address":"00:11:22:33:44:55","name":"Pixel Buds","profiles":["a2dp","hfp"],"battery":80}"""

  val heartRate =
    """{"op":"advertise","address":"C0:FF:EE:00:00:01","name":"HRM","rssi":-60,
       "serviceUuids":["180D"],"manufacturerData":{"0x00E0":"0102"},
       "serviceData":{"180D":{"text":"hi"}},
       "gatt":{"services":[{"uuid":"180D","characteristics":[
         {"uuid":"2A37","properties":["read","notify"],"value":[0,72]}]}]}}"""

  val canned =
    """{"tokensPerSecond":30,"rules":[
         {"match":"about (\\w+)","reply":{"functionCalls":[
           {"name":"search","arguments":{"query":"${'$'}1","nested":{"any":[1,true]}}}]}},
         {"after":"search","reply":{"text":"Try ${'$'}{title:3}"}}]}"""
}
