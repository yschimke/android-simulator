package ee.schimke.composeai.cli.simulator.mcp

import com.google.common.truth.Truth.assertThat
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.mcp.protocol.CallToolResult
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonObject
import org.junit.rules.TemporaryFolder

/**
 * App Functions as tools ([AppFunctionTools]) against a stand-in simulator that answers
 * `appfunctions describe` with two functions and `appfunctions execute` as androidx's service does:
 * `pending` at once, then an `appFunction` event with the result document.
 */
val AppFunctionToolsTest by testSuite {
  testFixture { AppFunctionToolsFixture() } closeWith
    {
      tearDown()
      tmp.delete()
    } asContextForEach
    {
      test("without opting in, no app functions are read or exposed") {
        val mcp = mcp().also { server = it }
        val launch = mcp.call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })

        assertThat(launch.isError).isNull()
        assertThat(launch.structuredContent!!.containsKey("appFunctions")).isFalse()
        assertThat(mcp.toolDefs().map { it.name })
          .containsExactlyElementsIn(SimulatorMcp.TOOL_NAMES)
        assertThat(started.single()).doesNotContain("--sdk")
        assertThat(sent.readText()).doesNotContain("appfunctions")
      }

      test("a launch that opts in exposes each function as a tool with its schemas") {
        val mcp = mcp().also { server = it }
        val launch =
          mcp.call(
            SimulatorMcp.LAUNCH,
            buildJsonObject {
              put("apk", apk().path)
              put("appFunctions", true)
            },
          )

        assertThat(launch.isError).isNull()
        // App Functions are API 36's, which the default level has: no level is named.
        assertThat(started.single()).doesNotContain("--sdk")
        val exposed = launch.structuredContent!!["appFunctions"]!!.jsonObject["tools"]!!.jsonArray
        assertThat(exposed.map { it.jsonObject["tool"]!!.jsonPrimitive.content })
          .containsExactly("app_add", "app_fail")
        assertThat(toolsChanged.await(5, TimeUnit.SECONDS)).isTrue()

        val add = mcp.toolDefs().single { it.name == "app_add" }
        assertThat(add.description).startsWith("Adds a to b.")
        assertThat(add.description).contains("com.example.notes.NoteFunctions#add")
        assertThat(
            add.inputSchema.jsonObject["required"]!!.jsonArray.map { it.jsonPrimitive.content },
          )
          .containsExactly("a", "b")
        assertThat(add.outputSchema!!["properties"]!!.jsonObject.keys).containsExactly("result")
        assertThat(
            add.meta!![AppFunctionTools.META_KEY]!!.jsonObject["package"]!!.jsonPrimitive.content,
          )
          .isEqualTo("com.example.notes")
        val fail = mcp.toolDefs().single { it.name == "app_fail" }
        assertThat(fail.description).contains("Not enabled by default")
      }

      test("calling a tool executes the function and waits for its answer") {
        val mcp = mcp(appFunctions = true).also { server = it }
        mcp.call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })

        val result =
          mcp.call(
            "app_add",
            buildJsonObject {
              put("a", 20)
              put("b", 22)
            },
          )

        assertThat(result.isError).isNull()
        assertThat(result.structuredContent!!["result"]!!.jsonPrimitive.int).isEqualTo(42)
        val execute =
          sent
            .readLines()
            .map { Json.parseToJsonElement(it).jsonObject }
            .single { it.containsKey("execute") }
        assertThat(execute["cmd"]!!.jsonPrimitive.content).isEqualTo("appfunctions")
        assertThat(execute["service"]!!.jsonPrimitive.content)
          .isEqualTo("com.example.notes.NotesService")
        assertThat(execute["params"]!!.jsonObject["a"]!!.jsonPrimitive.int).isEqualTo(20)
      }

      test("a function's error is an error result naming its code") {
        val mcp = mcp(appFunctions = true).also { server = it }
        mcp.call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })

        val result = mcp.call("app_fail", JsonObject(emptyMap()))

        assertThat(result.isError).isTrue()
        val error = result.structuredContent!!["error"]!!.jsonObject
        assertThat(error["name"]!!.jsonPrimitive.content).isEqualTo("ERROR_DISABLED")
        assertThat(error["code"]!!.jsonPrimitive.int).isEqualTo(1002)
      }

      test("a server that exposes them still lets a launch opt out, and stop removes them") {
        val mcp = mcp(appFunctions = true).also { server = it }
        val first =
          mcp.call(
            SimulatorMcp.LAUNCH,
            buildJsonObject {
              put("apk", apk().path)
              put("appFunctions", false)
            },
          )
        assertThat(first.structuredContent!!.containsKey("appFunctions")).isFalse()

        val second =
          mcp.call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", tmp.newFile("b.apk").path) })
        val id = second.structuredContent!!["simulator"]!!.jsonPrimitive.content
        assertThat(mcp.toolDefs().map { it.name }).contains("app_add")

        mcp.call(SimulatorMcp.STOP, buildJsonObject { put("simulator", id) })
        assertThat(mcp.toolDefs().map { it.name }).doesNotContain("app_add")
        val gone = runBlocking { mcp.handle("app_add", JsonObject(emptyMap())) }
        assertThat(gone).isNull()
      }

      test("each device's call gets its own device's answer") {
        val mcp =
          SimulatorMcp(
              start = { _, _ -> ProcessBuilder("bash", "-c", pairedFake()).start() },
              readyTimeoutMs = 10_000,
              commandTimeoutMs = 10_000,
              bridgeFile = null,
              initialScreenshotTimeoutMs = 0,
              appFunctions = true,
            )
            .also { server = it }
        mcp.call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
        fun toolOn(device: String) =
          mcp.toolDefs().single {
            it.name.endsWith("_add") &&
              it.meta
                ?.get(AppFunctionTools.META_KEY)
                ?.jsonObject
                ?.get("device")
                ?.jsonPrimitive
                ?.content == device
          }

        val phone = toolOn("phone")
        val watch = toolOn("watch")
        assertThat(phone.name).isNotEqualTo(watch.name)
        runBlocking {
          val onPhone = async(Dispatchers.IO) { mcp.handle(phone.name, JsonObject(emptyMap()))!! }
          delay(500)
          val onWatch = mcp.handle(watch.name, JsonObject(emptyMap()))!!
          assertThat(onWatch.structuredContent!!["result"]!!.jsonPrimitive.int).isEqualTo(2)
          assertThat(onPhone.await().structuredContent!!["result"]!!.jsonPrimitive.int).isEqualTo(1)
        }
      }

      test("restarting one device leaves another device's pending call waiting") {
        val mcp =
          SimulatorMcp(
              start = { _, _ -> ProcessBuilder("bash", "-c", pairedFake()).start() },
              readyTimeoutMs = 10_000,
              commandTimeoutMs = 10_000,
              bridgeFile = null,
              initialScreenshotTimeoutMs = 0,
              appFunctions = true,
            )
            .also { server = it }
        mcp.call(SimulatorMcp.LAUNCH, buildJsonObject { put("apk", apk().path) })
        val phone =
          mcp.toolDefs().single {
            it.name.endsWith("_add") &&
              it.meta
                ?.get(AppFunctionTools.META_KEY)
                ?.jsonObject
                ?.get("device")
                ?.jsonPrimitive
                ?.content == "phone"
          }
        runBlocking {
          val onPhone = async(Dispatchers.IO) { mcp.handle(phone.name, JsonObject(emptyMap()))!! }
          delay(500)
          // The fake answers the phone's call as the watch's restart completes.
          val restart =
            withContext(Dispatchers.IO) {
              mcp.handle(SimulatorMcp.RESTART, buildJsonObject { put("device", "watch") })!!
            }
          assertThat(restart.isError).isNull()
          val result = onPhone.await()
          assertThat(result.isError).isNull()
          assertThat(result.structuredContent!!["result"]!!.jsonPrimitive.int).isEqualTo(1)
        }
      }

      test("a restart naming an app by any of its names replaces only that app's calls") {
        // By device, canonical name, or the package alias LaunchTopology.names gives.
        for (named in listOf("phone", "phone/com.example.notes", "com.example.notes", null)) {
          assertThat(replacedBy("phone/com.example.notes", named)).isTrue()
        }
        assertThat(replacedBy("phone", "phone/com.example.notes")).isTrue()
        assertThat(replacedBy("watch", "phone")).isFalse()
        assertThat(replacedBy("watch", "com.example.notes")).isFalse()
        assertThat(replacedBy("phone/com.example.notes", "com.example.lists")).isFalse()
      }

      test("names take the class, then the simulator, when functions would share one") {
        fun entry(sim: String, device: String?, id: String) =
          AppFunctionTools.Entry(
            sim,
            device,
            "com.example",
            buildJsonObject {
              put("id", id)
              putJsonObject("inputSchema") { put("type", "object") }
            },
          )
        val tools =
          AppFunctionTools.tools(
            listOf(
              entry("sim-1", null, "com.example.Notes#create"),
              entry("sim-1", null, "com.example.Lists#create"),
              entry("sim-1", null, "com.example.Notes#delete"),
              entry("sim-2", null, "com.example.Notes#delete"),
              entry("sim-1", null, "com.example.Notes#weird name!"),
            ),
          )
        assertThat(tools.map { it.name })
          .containsExactly(
            "app_Notes_create",
            "app_Lists_create",
            "app_sim_1_Notes_delete",
            "app_sim_2_Notes_delete",
            "app_weird_name",
          )
          .inOrder()
        assertThat(tools.all { it.name.length <= 64 && it.name.matches(Regex("[A-Za-z0-9_]+")) })
          .isTrue()
      }
    }
}

private class AppFunctionToolsFixture {
  val tmp = TemporaryFolder().apply { create() }

  val started = mutableListOf<List<String>>()

  val toolsChanged = CountDownLatch(1)

  val sent by lazy { tmp.newFile("sent.jsonl") }

  val describe =
    """
    {"package":"com.example.notes","services":[{"service":"com.example.notes.NotesService"}],
     "functions":["com.example.notes.NoteFunctions#add","com.example.notes.NoteFunctions#fail"],
     "canExecute":true,
     "metadata":[
      {"id":"com.example.notes.NoteFunctions#add","description":"Adds a to b.","typed":true,
       "service":"com.example.notes.NotesService","asset":"notes.xml",
       "inputSchema":{"type":"object","properties":{"a":{"type":"integer"},"b":{"type":"integer"}},"required":["a","b"]},
       "outputSchema":{"type":"object","properties":{"result":{"type":"integer"}}}},
      {"id":"com.example.notes.NoteFunctions#fail","typed":true,"enabledByDefault":false,
       "service":"com.example.notes.NotesService","asset":"notes.xml",
       "inputSchema":{"type":"object","properties":{}},
       "outputSchema":{"type":"object","properties":{}}}]}
    """
      .replace("\n", "")
      .replace(Regex(" {2,}"), "")

  fun fake(): String =
    """
    echo '{"event":"ready","package":"com.example.notes","width":540,"height":960}'
    while IFS= read -r line; do
      printf '%s\n' "${'$'}line" >> '${sent.path}'
      id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
      case "${'$'}line" in
        *'"describe":true'*)
          printf '{"id":%s,"ok":true,"result":%s}\n' "${'$'}id" '$describe' ;;
        *'"execute":"com.example.notes.NoteFunctions#add"'*)
          echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"requestId\":7,\"function\":\"com.example.notes.NoteFunctions#add\",\"pending\":true}}"
          echo '{"event":"appFunction","requestId":7,"function":"com.example.notes.NoteFunctions#add","result":{"androidAppfunctionsReturnValue":42}}' ;;
        *'"execute":"com.example.notes.NoteFunctions#fail"'*)
          echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"requestId\":8,\"function\":\"com.example.notes.NoteFunctions#fail\",\"error\":{\"code\":1002,\"message\":\"disabled\"}}}" ;;
        *)
          echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{}}" ;;
      esac
    done
    """
      .trimIndent()

  fun mcp(appFunctions: Boolean = false) =
    SimulatorMcp(
      start = { args, _ ->
        started += args
        ProcessBuilder("bash", "-c", fake()).start()
      },
      readyTimeoutMs = 10_000,
      commandTimeoutMs = 10_000,
      bridgeFile = null,
      initialScreenshotTimeoutMs = 0,
      appFunctions = appFunctions,
      onToolsChanged = { toolsChanged.countDown() },
    )

  var server: SimulatorMcp? = null

  fun tearDown() = server?.shutdown() ?: Unit

  fun SimulatorMcp.call(name: String, args: JsonObject): CallToolResult = runBlocking {
    handle(name, args)!!
  }

  fun apk(): File = tmp.newFile("app.apk").apply { writeText("not really an apk") }

  /**
   * A paired launch: each device's JVM numbers its requests from 1, and the watch answers both
   * calls' events, its own first, while the phone's call still waits.
   */
  fun pairedFake(): String =
    """
    echo '{"event":"launch","apps":["phone","watch"]}'
    echo '{"event":"ready","device":"phone","package":"com.example.notes"}'
    echo '{"event":"ready","device":"watch","package":"com.example.notes"}'
    while IFS= read -r line; do
      id=$(printf '%s' "${'$'}line" | sed -n 's/.*"id":\([0-9]*\).*/\1/p')
      case "${'$'}line" in
        *'"describe":true'*)
          printf '{"id":%s,"ok":true,"result":%s}\n' "${'$'}id" '$describe' ;;
        *'"execute"'*'"device":"phone"'*)
          echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"requestId\":1,\"pending\":true}}" ;;
        *'"cmd":"restart"'*)
          echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{}}"
          echo '{"event":"appFunction","device":"phone","requestId":1,"function":"com.example.notes.NoteFunctions#add","result":{"androidAppfunctionsReturnValue":1}}' ;;
        *'"execute"'*'"device":"watch"'*)
          echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{\"requestId\":1,\"pending\":true}}"
          echo '{"event":"appFunction","device":"watch","requestId":1,"function":"com.example.notes.NoteFunctions#add","result":{"androidAppfunctionsReturnValue":2}}'
          echo '{"event":"appFunction","device":"phone","requestId":1,"function":"com.example.notes.NoteFunctions#add","result":{"androidAppfunctionsReturnValue":1}}' ;;
        *)
          echo "{\"id\":${'$'}id,\"ok\":true,\"result\":{}}" ;;
      esac
    done
    """
      .trimIndent()
}
