package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.scenario.BROWSER_DEVICE
import ee.schimke.composeai.simulator.scenario.BROWSER_HOST
import ee.schimke.composeai.simulator.scenario.BROWSER_NONE
import ee.schimke.composeai.simulator.scenario.ScenarioPhoneSteps
import ee.schimke.composeai.simulator.scenario.ScenarioRunner
import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** The phone-app steps of `--scenario`: labels, `waitFor`, `browser`, `include` and `matrix`. */
val ScenarioPhoneStepsTest by testSuite {
  testFixture { ScenarioPhoneStepsFixture() } closeWith
    {
      cleanUp()
    } asContextForEach
    {
      test("a label is a text, else a description, else a text containing it") {
        val phone = FakePhone(listOf(Node(desc = "Settings"), Node(text = "Connect to radio")))
        val report =
          run(
            """
        steps:
          - tap: Settings
          - tap: Connect
        """,
            phone,
          )
        assertTrue(report.passed, report.toJson().toString())
        val taps = cmds(phone, "tap")
        assertEquals("Settings", taps[0]["desc"]?.jsonPrimitive?.content)
        assertEquals("Connect", taps[1]["textContains"]?.jsonPrimitive?.content)
        // Each tap waits for the screen to settle.
        assertEquals(
          2,
          cmds(phone, "wait").count { it["until"]?.jsonPrimitive?.content == "still" },
        )
      }

      test("index chooses among matches, -1 the last") {
        val phone = FakePhone(listOf(Node(text = "Connect"), Node(text = "Connect")))
        val report =
          run(
            """
        steps:
          - tap: { label: Connect, index: -1, settle: false }
        """,
            phone,
          )
        assertTrue(report.passed, report.toJson().toString())
        assertEquals(1, cmds(phone, "tap").single()["index"]?.jsonPrimitive?.intOrNull)
        assertTrue(cmds(phone, "wait").isEmpty())
      }

      test(
        "an optional tap does nothing when the label isn't shown, a required one fails with the screen",
      ) {
        val phone = FakePhone(listOf(Node(text = "BLE")))
        val report =
          run(
            """
        steps:
          - tap: { label: Grant permission, optional: true }
          - tap: Missing
        """,
            phone,
          )
        assertTrue(report.steps[0].passed)
        assertFalse(report.steps[1].passed)
        assertTrue(report.steps[1].error!!.contains("[BLE]"), report.steps[1].error)
        assertTrue(cmds(phone, "tap").isEmpty())
      }

      test("waitFor polls until a label is shown, and fails with what the screen has") {
        val phone = FakePhone(listOf(Node(text = "Scanning")))
        phone.onWait = { n -> if (n == 3) phone.screen = listOf(Node(text = "MeshCore-SIM1")) }
        val report =
          run(
            """
        steps:
          - waitFor: MeshCore-SIM1
          - waitFor: { label: Nowhere, timeoutMs: 0 }
        """,
            phone,
          )
        assertTrue(report.steps[0].passed, report.toJson().toString())
        assertTrue(cmds(phone, "wait").all { it["ms"]?.jsonPrimitive?.intOrNull == 500 })
        assertTrue(phone.waits >= 3)
        assertFalse(report.steps[1].passed)
        assertTrue(report.steps[1].error!!.contains("MeshCore-SIM1"), report.steps[1].error)
      }

      test("waitFor gone waits for a label to leave") {
        val phone = FakePhone(listOf(Node(text = "Connecting…")))
        phone.onWait = { phone.screen = emptyList() }
        val report = run("steps:\n  - waitFor: { label: Connecting, gone: true }", phone)
        assertTrue(report.passed, report.toJson().toString())
      }

      test("waitFor an event matches its fields, new ones only when asked") {
        val phone = FakePhone(emptyList())
        phone.events += buildJsonObject {
          put("event", "gatt")
          put("op", "read")
        }
        phone.onWait = { n ->
          if (n == 2) {
            phone.events += buildJsonObject {
              put("event", "gatt")
              put("op", "write")
              put("address", "C0:FF:EE:12:34:56")
            }
          }
        }
        val report =
          run(
            """
        steps:
          - waitFor: { event: gatt, op: read }
          - waitFor: { event: gatt, op: write, new: true }
            expect:
              last.address: "C0:FF:EE:12:34:56"
          - waitFor: { event: gatt, op: notify, timeoutMs: 0 }
        """,
            phone,
          )
        assertTrue(report.steps[0].passed)
        assertTrue(report.steps[1].passed, report.toJson().toString())
        assertFalse(report.steps[2].passed)
        assertTrue(report.steps[2].error!!.contains("no gatt event"), report.steps[2].error)
      }

      test("a step's device scopes the events waitFor matches") {
        val phone = FakePhone(emptyList())
        phone.events += buildJsonObject {
          put("event", "gatt")
          put("op", "write")
          put("device", "watch")
        }
        phone.onWait = { n ->
          if (n == 2) {
            phone.events += buildJsonObject {
              put("event", "gatt")
              put("op", "write")
              put("device", "phone/com.example")
            }
          }
        }
        val report =
          run(
            """
        steps:
          - device: phone
            waitFor: { event: gatt, op: write }
            expect:
              last.device: phone/com.example
          - device: watch
            waitFor: { event: gatt, op: write }
            expect:
              last.device: watch
        """,
            phone,
          )
        assertTrue(report.passed, report.toJson().toString())
        assertTrue(phone.waits >= 2)
        assertTrue(ScenarioPhoneSteps.fromDevice(buildJsonObject { put("event", "x") }, "phone"))
        assertFalse(
          ScenarioPhoneSteps.fromDevice(buildJsonObject { put("device", "phone2/x") }, "phone"),
        )
      }

      test("a step naming an app by its package matches that app's events") {
        // com.example alone on the phone (named `phone`); com.other and com.third share the watch.
        val (_, aliases) =
          LaunchTopology.names(
            listOf(
              LaunchTopology.App("phone", File("com.example.apk")),
              LaunchTopology.App("watch", File("com.other.apk")),
              LaunchTopology.App("watch", File("com.third.apk")),
            ),
          ) {
            it.nameWithoutExtension
          }
        fun event(device: String) = buildJsonObject {
          put("event", "gatt")
          put("op", "write")
          put("device", device)
        }
        val phone = FakePhone(emptyList())
        phone.events += event("watch/com.other")
        phone.events += event("phone")
        phone.events += event("watch/com.third")
        val spec =
          ScenarioRunner.parseScenario(
            """
            steps:
              - device: com.example
                waitFor: { event: gatt, op: write }
                expect: { last.device: phone }
              - device: com.third
                waitFor: { event: gatt, op: write }
                expect: { last.device: watch/com.third }
            """
              .trimIndent(),
            jsonFormat = false,
          )
        val report =
          ScenarioRunner.execute(spec, File(dir, "report"), phone, deviceAliases = { aliases })
        assertTrue(report.passed, report.toJson().toString())
        // Without the topology's aliases a package matches none of these.
        assertFalse(ScenarioPhoneSteps.fromDevice(event("phone"), "com.example"))
        assertTrue(ScenarioPhoneSteps.fromDevice(event("phone"), "com.example", aliases))
      }

      test("a scenario's launch false takes a fixture's switch off") {
        val scenario =
          StateFiles.launchFlags(
            Json.parseToJsonElement("""{"launcher":false,"browser":"device"}""").jsonObject,
            "--scenario",
          )
        val fixture = mapOf("--launcher" to emptyList<String>(), "--browser" to listOf("host"))
        val cell = mapOf("--font-scale" to listOf("1.3"))
        assertEquals(
          mapOf("--font-scale" to listOf("1.3"), "--browser" to listOf("device")),
          StateFiles.layerLaunch(cell, scenario, fixture),
        )
        assertEquals(
          listOf("app.apk", "--font-scale", "1.3", "--browser", "device"),
          StateFiles.withLaunchFlags(
            listOf("app.apk"),
            StateFiles.layerLaunch(cell, scenario, fixture),
          ),
        )
      }

      test("phone expectations ask the screen, info and events, never watchface status") {
        val phone = FakePhone(listOf(Node(text = "SimNode"), Node(text = "Alice")))
        phone.events += buildJsonObject {
          put("event", "error")
          put("kind", "bindService")
          put("intent", buildJsonObject { put("package", "com.google.android.gms") })
        }
        val report =
          run(
            """
        steps:
          - snapshot: connected
            expect:
              shown: [SimNode, Alice]
              notShown: Grant permission
              appErrors: 0
              info.activity: { contains: MainActivity }
          - expect:
              shown: Bob
        """,
            phone,
          )
        assertTrue(report.steps[0].passed, report.toJson().toString())
        assertEquals(5, report.steps[0].assertions.size)
        assertFalse(report.steps[1].passed)
        assertTrue(cmds(phone, "watchface").isEmpty())
      }

      test("appErrors counts the app's errors") {
        val phone = FakePhone(emptyList())
        phone.events += buildJsonObject {
          put("event", "error")
          put("kind", "startActivity")
          put("message", "ActivityNotFoundException")
        }
        val report = run("steps:\n  - expect: { appErrors: 0 }", phone)
        assertFalse(report.passed)
        assertTrue(report.steps[0].assertions.single().detail!!.contains("ActivityNotFound"))
      }

      test("browser steps follow the launch's mode") {
        val yaml =
          """
      steps:
        - browser: { waitFor: open }
        - browser: { fill: "input[name=username]", value: ada }
        - browser: { click: "text=Log in" }
      """
        fun phone() =
          FakePhone(listOf(Node(text = "username"), Node(text = "Log in"))).apply {
            events += buildJsonObject {
              put("event", "browser")
              put("op", "open")
              put("url", "https://idp.example/authorize")
            }
          }

        // host: the CLI's browser command, with CSS selectors.
        val host = phone()
        assertTrue(run(yaml, host, BROWSER_HOST).passed)
        val ops = cmds(host, "browser")
        assertEquals(listOf("fill", "click"), ops.map { it["op"]?.jsonPrimitive?.content })
        assertEquals("ada", ops[0]["value"]?.jsonPrimitive?.content)
        assertEquals("input[name=username]", ops[0]["selector"]?.jsonPrimitive?.content)

        // device: taps and text on the device's browser screen.
        val device = phone()
        val deviceReport =
          run(
            """
        steps:
          - browser: { fill: username, value: ada }
          - browser: { click: Log in }
        """,
            device,
            BROWSER_DEVICE,
          )
        assertTrue(deviceReport.passed, deviceReport.toJson().toString())
        assertEquals(2, cmds(device, "tap").size)
        assertEquals("ada", cmds(device, "text").single()["text"]?.jsonPrimitive?.content)
        assertTrue(cmds(device, "browser").isEmpty())

        // none: a page can't be filled.
        val none = phone()
        val noneReport = run(yaml, none, BROWSER_NONE)
        assertTrue(noneReport.steps[0].passed)
        assertTrue(noneReport.steps[1].error!!.contains("needs --browser host or device"))
      }

      test("a script-mode browser step answers the page with its redirect") {
        val phone = FakePhone(emptyList())
        val report = run("steps:\n  - browser: { url: \"rcha://auth-callback?code=1\" }", phone)
        assertTrue(report.passed, report.toJson().toString())
        val sent = cmds(phone, "browser").single()
        assertEquals("rcha://auth-callback?code=1", sent["url"]?.jsonPrimitive?.content)
      }

      test("include expands groups and files, with a device for each step") {
        File(dir, "common").mkdirs()
        File(dir, "common/pair.yaml")
          .writeText(
            """
            groups:
              grant:
                - tap: { label: Grant permission, optional: true }
            steps:
              - tap: BLE
              - include: grant
            """
              .trimIndent(),
          )
        val spec =
          ScenarioRunner.parseScenario(
            """
            name: with-includes
            groups:
              connect:
                - tap: Connect
                - waitFor: SimNode
            steps:
              - include: common/pair.yaml
                device: phone
              - include: [connect, { file: common/pair.yaml, group: grant }]
            """
              .trimIndent(),
            jsonFormat = false,
            baseDir = dir,
          )
        assertEquals(5, spec.steps.size)
        assertEquals("BLE", spec.steps[0]["tap"]?.jsonPrimitive?.content)
        assertEquals("phone", spec.steps[1]["device"]?.jsonPrimitive?.content)
        assertEquals("SimNode", spec.steps[3]["waitFor"]?.jsonPrimitive?.content)
        assertNull(spec.steps[4]["device"])
      }

      test("an include cycle or a missing group is an error") {
        val cycle =
          assertFailsWith<IllegalArgumentException> {
            ScenarioRunner.parseScenario(
              "groups:\n  a: [{ include: b }]\n  b: [{ include: a }]\nsteps:\n  - include: a",
              jsonFormat = false,
            )
          }
        assertTrue(cycle.message!!.contains("include cycle"), cycle.message)
        val missing =
          assertFailsWith<IllegalArgumentException> {
            ScenarioRunner.parseScenario(
              "steps:\n  - include: nowhere.yaml",
              jsonFormat = false,
              baseDir = dir,
            )
          }
        assertTrue(missing.message!!.contains("no such include file"), missing.message)
      }

      test("a scenario names its fixtures, browser and launch flags") {
        val spec =
          ScenarioRunner.parseScenario(
            """
            state: fixtures/companion.yaml
            browser: device
            launch: { launcher: true }
            steps: []
            """
              .trimIndent(),
            jsonFormat = false,
            baseDir = dir,
          )
        assertEquals(listOf(File(dir, "fixtures/companion.yaml").absoluteFile), spec.state)
        val flags = StateFiles.launchFlags(spec.launch!!, "--scenario")
        assertEquals(mapOf("--browser" to listOf("device"), "--launcher" to emptyList()), flags)
        val bad =
          assertFailsWith<IllegalArgumentException> {
            StateFiles.launchFlags(Json.parseToJsonElement("""{"scenario":"x"}""").jsonObject, "s")
          }
        assertTrue(bad.message!!.contains("cannot come from a scenario"), bad.message)
      }

      test("a matrix is every combination of its axes") {
        val matrix =
          Json.parseToJsonElement(
              """{"theme":["light","dark"],"device":["phone","tablet"],"locale":["de-DE"],"fontScale":[1.3]}""",
            )
            .jsonObject
        val cells = ScenarioMatrix.cells(matrix)
        assertEquals(4, cells.size)
        // Axes in their own order, the first varying slowest.
        assertEquals("phone-de-DE-1.3-light", cells[0].name)
        assertEquals("tablet-de-DE-1.3-dark", cells[3].name)
        assertEquals(
          mapOf("--device" to listOf("phone"), "--font-scale" to listOf("1.3")),
          ScenarioMatrix.flags(cells[0]),
        )
        val prologue = ScenarioMatrix.prologue(cells[1])
        assertEquals(
          listOf("+de-rDE", "+night"),
          prologue
            .filter { it["cmd"]?.jsonPrimitive?.content == "qualifiers" }
            .map { it["value"]?.jsonPrimitive?.content },
        )
        assertEquals("+fr", ScenarioMatrix.localeQualifier("fr"))
        assertEquals("+pt-rBR", ScenarioMatrix.localeQualifier("pt_BR"))
        assertEquals("+de-rDE", ScenarioMatrix.localeQualifier("de-rDE"))
        assertFailsWith<IllegalArgumentException> {
          ScenarioMatrix.cells(Json.parseToJsonElement("""{"color":["red"]}""").jsonObject)
        }
        assertFailsWith<IllegalArgumentException> {
          ScenarioMatrix.cells(Json.parseToJsonElement("""{"device":["watch"]}""").jsonObject)
        }
      }

      test("a matrix run launches each cell with its own report and sums them up") {
        val cells =
          ScenarioMatrix.cells(Json.parseToJsonElement("""{"theme":["light","dark"]}""").jsonObject)
        val launched = mutableListOf<Pair<String, File>>()
        val exit =
          ScenarioMatrix.run(cells, dir) { cell, reportDir ->
            launched += cell.name to reportDir
            if (cell.values["theme"] == "dark") 2 else 0
          }
        assertEquals(2, exit)
        assertEquals(listOf("light", "dark"), launched.map { it.first })
        assertEquals(File(dir, "dark"), launched[1].second)
        val report = Json.parseToJsonElement(File(dir, "report.json").readText()).jsonObject
        assertEquals(JsonPrimitive(false), report["ok"])
        assertEquals(2, (report["cells"] as JsonArray).size)
        assertEquals(
          listOf(
            "app.apk",
            "--scenario",
            "s.yaml",
            "--report-dir",
            File(dir, "light").absolutePath,
          ),
          ScenarioMatrix.childArgs(
            listOf("app.apk", "--report-dir", "old", "--scenario", "s.yaml"),
            File(dir, "light"),
          ),
        )
        val cell =
          ScenarioMatrix.currentCell(mapOf(ScenarioMatrix.CELL_ENV to """{"theme":"dark"}"""))
        assertEquals(mapOf("theme" to "dark"), cell?.values)
      }

      test("MeshCore's pairing flow runs as a scenario against its radio") {
        // The flow of scripts/simulator in meshcore-mobile, with the screens the app moves through.
        val phone = FakePhone(listOf(Node(text = "BLE"), Node(text = "USB")))
        val sentTaps = mutableListOf<String>()
        phone.onWait = {
          val lastTap =
            cmds(phone, "tap").lastOrNull()?.let { tap ->
              listOf("text", "desc", "textContains", "descContains").firstNotNullOfOrNull {
                tap[it]?.jsonPrimitive?.content
              }
            }
          if (lastTap != null && sentTaps.lastOrNull() != lastTap) sentTaps += lastTap
          phone.screen =
            when (sentTaps.lastOrNull()) {
              "BLE" -> listOf(Node(text = "Grant permission"))
              "Grant permission" -> listOf(Node(text = "MeshCore-SIM1"), Node(text = "Connect"))
              "Connect" -> listOf(Node(text = "SimNode"), Node(text = "Alice"))
              else -> phone.screen
            }
          if (sentTaps.lastOrNull() == "Connect" && phone.events.isEmpty()) {
            phone.events += buildJsonObject {
              put("event", "gatt")
              put("op", "write")
            }
          }
        }
        val file = File(dir, "pair_companion.yaml")
        file.writeText(File(MESHCORE_SCENARIO).readText())
        val spec = ScenarioRunner.parseScenarioFile(file)
        val report = ScenarioRunner.execute(spec, File(dir, "report"), phone)
        assertTrue(report.passed, report.toJson().toString())
        assertEquals(listOf("BLE", "Grant permission", "Connect"), sentTaps)
        assertTrue(cmds(phone, "watchface").isEmpty())
      }
    }
}

private class ScenarioPhoneStepsFixture {
  val dir: File = Files.createTempDirectory("scenario-phone-").toFile()

  fun cleanUp() = dir.deleteRecursively().let {}

  fun cmds(phone: FakePhone, name: String) =
    phone.sent.filter { it["cmd"]?.jsonPrimitive?.content == name }

  fun run(yaml: String, phone: FakePhone, browser: String = BROWSER_NONE) =
    ScenarioRunner.execute(
      ScenarioRunner.parseScenario(yaml.trimIndent(), jsonFormat = false, baseDir = dir),
      File(dir, "report"),
      phone,
      browserMode = browser,
    )
}

/** A node on the fake screen. */
private data class Node(val text: String? = null, val desc: String? = null)

/**
 * A phone: what [screen] shows answers `find` and `hierarchy`; each `wait` runs [onWait] (the app
 * moving on); every command is in [sent].
 */
private class FakePhone(var screen: List<Node>) : ScenarioRunner.Transport {
  val sent = mutableListOf<JsonObject>()
  val events = mutableListOf<JsonObject>()
  var waits = 0
  var onWait: (Int) -> Unit = {}
  var browserReply: JsonObject = buildJsonObject {}

  override fun awaitReady(expectedDevices: Int, timeoutMs: Long) {}

  override fun send(command: JsonObject, timeoutMs: Long): JsonObject {
    sent += command
    val result: JsonElement =
      when (command["cmd"]?.jsonPrimitive?.content) {
        "find" -> buildJsonObject { put("nodes", nodesJson(matching(command))) }
        "hierarchy" -> buildJsonObject { put("nodes", nodesJson(screen)) }
        "tap" -> buildJsonObject { put("tapped", true) }
        "wait" -> {
          waits++
          onWait(waits)
          buildJsonObject { put("still", true) }
        }
        "info" -> buildJsonObject { put("activity", "com.example/.MainActivity") }
        "browser" -> browserReply
        "screenshot" -> {
          val file = File(command.getValue("path").jsonPrimitive.content)
          javax.imageio.ImageIO.write(
            java.awt.image.BufferedImage(4, 4, java.awt.image.BufferedImage.TYPE_INT_ARGB),
            "png",
            file,
          )
          buildJsonObject { put("path", file.path) }
        }
        "watchface" -> error("a phone scenario must not ask for watchface status")
        else -> buildJsonObject {}
      }
    return buildJsonObject {
      put("ok", true)
      put("result", result)
    }
  }

  override fun events(): List<JsonObject> = events.toList()

  override fun close() {}

  private fun matching(sel: JsonObject): List<Node> {
    fun s(key: String) = sel[key]?.jsonPrimitive?.contentOrNull
    return screen.filter { n ->
      (s("text") == null || n.text == s("text")) &&
        (s("desc") == null || n.desc == s("desc")) &&
        (s("textContains") == null || n.text?.contains(s("textContains")!!) == true) &&
        (s("descContains") == null || n.desc?.contains(s("descContains")!!) == true)
    }
  }

  private fun nodesJson(nodes: List<Node>) = buildJsonArray {
    for (n in nodes) {
      add(
        buildJsonObject {
          n.text?.let { put("text", it) }
          n.desc?.let { put("desc", it) }
          put("bounds", buildJsonArray {})
        },
      )
    }
  }
}

/** The sample, from the module's directory (Gradle's working directory for tests). */
private val MESHCORE_SCENARIO: String =
  listOf(
      "../../samples/scenarios/meshcore/pair_companion.yaml",
      "samples/scenarios/meshcore/pair_companion.yaml",
    )
    .first { File(it).isFile }
