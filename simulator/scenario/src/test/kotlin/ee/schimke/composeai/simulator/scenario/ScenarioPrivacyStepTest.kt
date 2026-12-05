package ee.schimke.composeai.simulator.scenario

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put

class ScenarioPrivacyStepTest {

  private class FakeTransport(
    private val preConsentViolations: List<JsonObject>,
  ) : ScenarioRunner.Transport {
    val sent = mutableListOf<JsonObject>()

    override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {}

    override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
      sent += command
      return when ((command["cmd"] as? JsonPrimitive)?.contentOrNull) {
        "privacy" ->
          buildJsonObject {
            put("ok", true)
            put(
              "result",
              buildJsonObject {
                put("enabled", true)
                put("preConsentViolations", JsonArray(preConsentViolations))
              },
            )
          }
        "find" ->
          buildJsonObject {
            put("ok", true)
            put(
              "result",
              buildJsonObject {
                put(
                  "nodes",
                  buildJsonArray { add(buildJsonObject { put("text", "Accept") }) },
                )
              },
            )
          }
        else ->
          buildJsonObject {
            put("ok", true)
            put("result", buildJsonObject {})
          }
      }
    }

    override fun events(): List<JsonObject> = emptyList()

    override fun close() {}
  }

  @Test
  fun failsWhenTrackerLeavesBeforeConsentIsAccepted() {
    val violation = buildJsonObject {
      put(
        "summary",
        "com.google.firebase.analytics sent Advertising ID via firebase to app-measurement.com",
      )
    }
    val transport = FakeTransport(listOf(violation))
    val phone = ScenarioPhoneSteps(transport, BROWSER_NONE)
    val err =
      assertFailsWith<IllegalStateException> {
        phone.noTrackingBeforeConsent(
          JsonPrimitive("Accept"),
          ScenarioPhoneSteps.Target(null, null),
        )
      }
    assertTrue("noTrackingBeforeConsent failed" in err.message.orEmpty())
    assertTrue("app-measurement.com" in err.message.orEmpty())
  }

  @Test
  fun passesTapsConsentLabelAndMarksConsentGrantedWhenClean() {
    val transport = FakeTransport(emptyList())
    val phone = ScenarioPhoneSteps(transport, BROWSER_NONE)
    phone.noTrackingBeforeConsent(
      JsonPrimitive("Accept"),
      ScenarioPhoneSteps.Target(null, null),
    )
    val cmds = transport.sent.mapNotNull { (it["cmd"] as? JsonPrimitive)?.contentOrNull }
    assertTrue("tap" in cmds)
    val consentCmd =
      transport.sent.last { (it["cmd"] as? JsonPrimitive)?.contentOrNull == "privacy" }
    assertEquals("Accept", (consentCmd["consentLabel"] as? JsonPrimitive)?.contentOrNull)
  }
}
