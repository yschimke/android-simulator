package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.scenario.INPUT_MODE_KEYBOARD
import ee.schimke.composeai.simulator.scenario.INPUT_MODE_SCREEN_READER
import ee.schimke.composeai.simulator.scenario.INPUT_MODE_SWITCH
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Tests assistive-tech scenario steps (`a11y*`, `expect.announced`, `--input-mode`) and reports.
 */
val ScenarioAssistiveTechTest by testSuite {
  testFixture { ScenarioAssistiveTechFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test(
        "label flow reruns in screen-reader mode without changes and writes transcript to report",
      ) {
        val transport = FakeAssistiveTransport()
        val report =
          runScenario(
            """
        name: order-flow
        steps:
          - tap: "Add item"
          - tap: "Submit"
            expect:
              announced:
                - "Add item"
                - "Submit"
        """,
            transport,
            INPUT_MODE_SCREEN_READER,
          )

        assertTrue(report.passed, "expected screen-reader run to pass: ${report.steps}")
        val srCmds = transport.sent.filter { it["cmd"]?.jsonPrimitive?.content == "screenReader" }
        assertTrue(srCmds.any { it["op"]?.jsonPrimitive?.content == "enable" })
        assertTrue(
          srCmds.any {
            it["op"]?.jsonPrimitive?.content == "to" &&
              it["label"]?.jsonPrimitive?.content == "Add item"
          },
        )
        assertTrue(srCmds.any { it["op"]?.jsonPrimitive?.content == "activate" })
        assertTrue(transport.sent.none { it["cmd"]?.jsonPrimitive?.content == "tap" })

        val json = Json.parseToJsonElement(report.reportFile.readText()).jsonObject
        val a11y = json["accessibility"]?.jsonObject
        assertNotNull(a11y)
        assertEquals("screen-reader", a11y["inputMode"]?.jsonPrimitive?.content)
        val transcriptTexts =
          a11y["transcript"]!!.jsonArray.map { it.jsonObject["text"]!!.jsonPrimitive.content }
        assertTrue(transcriptTexts.any { it.contains("Add item") })
        assertTrue(transcriptTexts.any { it.contains("Submit") })
      }

      test("screen-reader mode fails when an unlabelled control is unreachable") {
        val transport = FakeAssistiveTransport(unreachableLabels = setOf("Remove item"))
        val report =
          runScenario(
            """
        name: faulty-order-flow
        steps:
          - tap: "Add item"
          - tap: "Remove item"
        """,
            transport,
            INPUT_MODE_SCREEN_READER,
          )

        assertFalse(report.passed)
        assertTrue(report.steps[1].error?.contains("unreachable") == true)
        val a11y = report.accessibility
        assertNotNull(a11y)
        assertEquals(1, a11y["unreachable"]!!.jsonArray.size)
        assertEquals(1, a11y["unlabelled"]!!.jsonArray.size)
      }

      test("label flow reruns in keyboard mode via focus commands") {
        val transport = FakeAssistiveTransport()
        val report =
          runScenario(
            """
        name: keyboard-order-flow
        steps:
          - tap: "Name"
          - text: "Ada"
          - tap: "Submit"
        """,
            transport,
            INPUT_MODE_KEYBOARD,
          )

        assertTrue(report.passed, "expected keyboard run to pass: ${report.steps}")
        val focusCmds = transport.sent.filter { it["cmd"]?.jsonPrimitive?.content == "focus" }
        assertTrue(
          focusCmds.any {
            it["op"]?.jsonPrimitive?.content == "to" &&
              it["label"]?.jsonPrimitive?.content == "Name"
          },
        )
        assertTrue(
          focusCmds.any {
            it["op"]?.jsonPrimitive?.content == "to" &&
              it["label"]?.jsonPrimitive?.content == "Submit"
          },
        )
        assertTrue(focusCmds.any { it["op"]?.jsonPrimitive?.content == "activate" })
        assertTrue(transport.sent.none { it["cmd"]?.jsonPrimitive?.content == "tap" })
        assertEquals("keyboard", report.accessibility?.get("inputMode")?.jsonPrimitive?.content)
      }

      test("switch mode passes switchAccess flag to screenReader") {
        val transport = FakeAssistiveTransport()
        val report =
          runScenario(
            """
        name: switch-flow
        steps:
          - tap: "Submit"
        """,
            transport,
            INPUT_MODE_SWITCH,
          )

        assertTrue(report.passed)
        val toCmd =
          transport.sent.first {
            it["cmd"]?.jsonPrimitive?.content == "screenReader" &&
              it["op"]?.jsonPrimitive?.content == "to"
          }
        assertEquals(true, toCmd["switchAccess"]?.jsonPrimitive?.booleanOrNull)
      }

      test("explicit a11yNext, a11yTo, a11yActivate steps and expect announced work") {
        val transport = FakeAssistiveTransport()
        val report =
          runScenario(
            """
        name: explicit-a11y
        steps:
          - a11yNext: true
            expect:
              announced: "Order, heading"
          - a11yTo: "Submit"
          - a11yActivate: true
            expect:
              announced: "Submit, button"
        """,
            transport,
            INPUT_MODE_SCREEN_READER,
          )

        assertTrue(report.passed, "expected explicit a11y steps to pass: ${report.steps}")
      }
    }
}

private class ScenarioAssistiveTechFixture {
  val dir: File = Files.createTempDirectory("scenario-a11y-").toFile()

  fun cleanUp() = dir.deleteRecursively().let {}

  fun runScenario(yaml: String, transport: FakeAssistiveTransport, inputMode: String) =
    ScenarioRunner.execute(
      ScenarioRunner.parseScenario(yaml.trimIndent(), jsonFormat = false, baseDir = dir),
      File(dir, "report"),
      transport,
      inputMode = inputMode,
    )
}

private class FakeAssistiveTransport(
  private val unreachableLabels: Set<String> = emptySet(),
) : ScenarioRunner.Transport {
  val sent = mutableListOf<JsonObject>()
  val events = mutableListOf<JsonObject>()
  private val transcript = mutableListOf<JsonObject>()
  private val unlabelled = mutableListOf<JsonObject>()
  private val srUnreachable = mutableListOf<JsonObject>()
  private val focusUnreachable = mutableListOf<JsonObject>()
  private var focusedLabel: String? = null
  private var screenReaderEnabled = false

  override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {}

  override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
    sent += command
    val cmd = command["cmd"]?.jsonPrimitive?.content
    val op = command["op"]?.jsonPrimitive?.contentOrNull
    return when (cmd) {
      "screenReader" -> handleScreenReader(op, command)
      "focus" -> handleFocus(op, command)
      "text" ->
        ok(buildJsonObject { put("typed", command["text"]?.jsonPrimitive?.content?.length ?: 0) })
      "wait" -> ok(buildJsonObject { put("still", true) })
      else -> ok(buildJsonObject {})
    }
  }

  private fun handleScreenReader(op: String?, command: JsonObject): JsonObject {
    return when (op) {
      "enable" -> {
        screenReaderEnabled = true
        ok(buildJsonObject { put("enabled", true) })
      }
      "next" -> {
        val ann = "Order, heading"
        recordAnnouncement(ann, "next")
        ok(buildJsonObject { put("announcement", ann) })
      }
      "to" -> {
        val label = command["label"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (label in unreachableLabels) {
          srUnreachable += buildJsonObject { put("target", "\"$label\"") }
          unlabelled += buildJsonObject { put("cls", "android.widget.ImageButton") }
          return buildJsonObject {
            put("ok", false)
            put("error", "\"$label\" is unreachable by screen-reader traversal")
          }
        }
        focusedLabel = label
        val ann = "$label, button"
        recordAnnouncement(ann, "to")
        ok(buildJsonObject { put("announcement", ann) })
      }
      "activate" -> {
        val label = focusedLabel ?: "unknown"
        ok(
          buildJsonObject {
            put("activated", true)
            put("announcement", "$label, button")
          },
        )
      }
      "transcript",
      "report" ->
        ok(
          buildJsonObject {
            put("enabled", screenReaderEnabled)
            put("transcript", JsonArray(transcript))
            put("unlabelled", JsonArray(unlabelled))
            put("unreachable", JsonArray(srUnreachable))
          },
        )
      else -> ok(buildJsonObject {})
    }
  }

  private fun handleFocus(op: String?, command: JsonObject): JsonObject {
    return when (op) {
      "to" -> {
        val label = command["label"]?.jsonPrimitive?.contentOrNull.orEmpty()
        if (label in unreachableLabels) {
          focusUnreachable += buildJsonObject { put("target", "\"$label\"") }
          return buildJsonObject {
            put("ok", false)
            put("error", "\"$label\" is unreachable by keyboard Tab traversal")
          }
        }
        focusedLabel = label
        ok(
          buildJsonObject {
            put("steps", 1)
            put("focused", buildJsonObject { put("text", label) })
          },
        )
      }
      "activate" -> ok(buildJsonObject { put("activated", true) })
      "report" ->
        ok(
          buildJsonObject {
            put("focusTraps", buildJsonArray {})
            put("invisibleFocus", buildJsonArray {})
            put("unreachable", JsonArray(focusUnreachable))
          },
        )
      else -> ok(buildJsonObject {})
    }
  }

  private fun recordAnnouncement(text: String, action: String) {
    val entry = buildJsonObject {
      put("text", text)
      put("action", action)
    }
    transcript += entry
    events += buildJsonObject {
      put("event", "screenReader")
      put("text", text)
      put("action", action)
    }
  }

  private fun ok(result: JsonObject) = buildJsonObject {
    put("ok", true)
    put("result", result)
  }

  override fun events(): List<JsonObject> = events.toList()

  override fun close() {}
}
