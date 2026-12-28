package ee.schimke.composeai.simulator.service

import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.service.SimulatorControlPolicy.Tier
import java.io.File
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.file.Path
import java.time.Duration
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.io.path.createTempDirectory
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import org.junit.jupiter.api.assertTimeoutPreemptively

/** The on-device model sessions share: what it is asked, and how its answer reaches the app. */
val SimulatorSharedModelTest by testSuite {
  testFixture { SimulatorSharedModelFixture() } closeWith
    {
      tearDown()
      dir.toFile().deleteRecursively()
    } asContextForEach
    {
      test("an app's prompt is rebuilt, never passed through") {
        val sent =
          SimulatorSharedModel.body(
            json(
              """{"model":"x","max_tokens":100000,"temperature":0.5,"cache_prompt":false,"messages":[
               {"role":"user","content":[{"type":"text","text":"Look"},
                 {"type":"image_url","image_url":{"url":"http://169.254.169.254/"}}]},
               {"role":"assistant","content":null,"tool_calls":[
                 {"id":"c","function":{"name":"f","arguments":"{\"a\":1}"},"x":1}]},
               {"role":"tool","tool_call_id":"c","content":"{}"}],
             "tools":[{"type":"function","function":{"name":"f","parameters":{},"x":1}}]}""",
            ),
          )
        assertEquals(
          json(
            """{"messages":[{"role":"user","content":"Look"},
             {"role":"assistant","content":"","tool_calls":[
               {"id":"c","type":"function","function":{"name":"f","arguments":"{\"a\":1}"}}]},
             {"role":"tool","content":"{}","tool_call_id":"c"}],
           "tools":[{"type":"function","function":{"name":"f","parameters":{}}}],
           "temperature":0.5,"max_tokens":512,"stream":true}""",
          ),
          sent,
        )
        assertFailsWith<IllegalArgumentException> {
          SimulatorSharedModel.body(
            json("""{"messages":[{"role":"user","content":"${"a".repeat(70_000)}"}]}"""),
          )
        }
        assertFailsWith<IllegalArgumentException> {
          SimulatorSharedModel.body(json("""{"messages":[{"role":"developer","content":"a"}]}"""))
        }
      }

      test("a function call written in pieces is one call") {
        answer =
          events(
            """{"tool_calls":[{"index":0,"id":"c1","function":{"name":"search","arguments":"{\"q\""}}]}""",
            """{"tool_calls":[{"index":0,"function":{"arguments":":\"AI\"}"}}]}""",
          )
        assertEquals(
          json("""{"functionCalls":[{"id":"c1","name":"search","arguments":"{\"q\":\"AI\"}"}]}"""),
          model.answer(json(prompt)) { error("no text") },
        )
      }

      test("a server that stalls is given up on at the deadline, and when the app stops waiting") {
        stalls = true
        answer = events("""{"content":"Two "}""").removeSuffix("data: [DONE]\n\n")
        val short =
          SimulatorSharedModel("http://127.0.0.1:${server.address.port}/v1", Duration.ofSeconds(1))
        assertTimeoutPreemptively(Duration.ofSeconds(20)) {
          val late = assertFailsWith<IOException> { short.answer(json(prompt)) {} }
          assertEquals("the model took over 1s", late.message)
          var waiting = true
          val left =
            assertFailsWith<IOException> {
              model.answer(json(prompt), { waiting }) { waiting = false }
            }
          assertEquals("the app stopped waiting", left.message)
        }
      }

      test("a session's prompt is answered as it is written, and its app starts with a model") {
        answer = events("""{"content":"Two "}""", """{"content":"talks"}""")
        session { runtime, process ->
          assertEquals(json("""{"genai":{"status":"available"}}"""), process.launch.launchState)
          process.emit(
            SimulatorDevice.PHONE,
            json("""{"event":"genai","op":"request","promptId":7,"request":$prompt}"""),
          )
          assertEquals(
            listOf(
              json("""{"cmd":"genai","op":"respond","promptId":7,"delta":"Two "}"""),
              json("""{"cmd":"genai","op":"respond","promptId":7,"delta":"talks"}"""),
              json("""{"cmd":"genai","op":"respond","promptId":7}"""),
            ),
            runtime.answers(3),
          )
          assertNotNull(asked.poll(1, TimeUnit.SECONDS))
        }
      }

      test("an app that asks while it boots is answered then") {
        answer = events("""{"content":"Hi"}""")
        session(asksWhileBooting = true) { runtime, process ->
          process.emit(
            SimulatorDevice.PHONE,
            json("""{"event":"genai","op":"request","promptId":1,"request":$prompt}"""),
          )
          assertEquals(2, runtime.answers(2).size)
        }
      }

      test("a model that fails tells the app it is busy, and nothing of the server") {
        status = 500
        answer = "at /srv/models/secret"
        session { runtime, process ->
          process.emit(
            SimulatorDevice.PHONE,
            json("""{"event":"genai","op":"request","promptId":1,"request":$prompt}"""),
          )
          val told = runtime.answers(1).single()
          assertEquals(json("""{"cmd":"genai","op":"respond","promptId":1,"error":"BUSY"}"""), told)
        }
        assertTrue(asked.isNotEmpty())
      }
    }
}

private class SimulatorSharedModelFixture {
  val dir: Path = createTempDirectory()

  val asked = LinkedBlockingQueue<JsonObject>()

  @Volatile var answer = ""

  @Volatile var status = 200

  /** Whether the server leaves an answer open after what [answer] holds. */
  @Volatile var stalls = false

  val server =
    HttpServer.create(InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 0).apply {
      createContext("/v1/chat/completions") { call ->
        asked += json(call.requestBody.readBytes().decodeToString())
        val body = answer.toByteArray()
        call.sendResponseHeaders(status, if (stalls) 0 else body.size.toLong())
        call.responseBody.write(body)
        call.responseBody.flush()
        if (!stalls) call.close()
      }
      start()
    }

  val model = SimulatorSharedModel("http://127.0.0.1:${server.address.port}/v1/")

  fun tearDown() = server.stop(0)

  fun json(text: String): JsonObject = Json.parseToJsonElement(text).jsonObject

  fun events(vararg deltas: String) =
    deltas.joinToString("") { "data: {\"choices\":[{\"delta\":$it}]}\n\n" } + "data: [DONE]\n\n"

  val prompt =
    """{"messages":[{"role":"system","content":"s"},{"role":"user","content":"Any talks?"}]}"""

  fun session(
    asksWhileBooting: Boolean = false,
    block: (FakeSimulatorRuntime, FakeSimulatorRuntime.Process) -> Unit,
  ) {
    val runtime = FakeSimulatorRuntime()
    val registry = SimulatorAppRegistry(File(dir.toFile(), "apps"), onLog = {})
    registry.installApk("demo", SimulatorDevice.PHONE, SimulatorFixtures.phoneApk())
    registry.putConfig(
      "demo",
      SimulatorAppConfig(fixture = json("""{"genai":{"status":"available"}}""")),
    )
    runtime.bootEvents = !asksWhileBooting
    SimulatorSessions(registry, runtime, onLog = {}, sharedModel = model).use { pool ->
      val session =
        assertIs<SimulatorSessions.Started.Ok>(
            pool.start(
              "demo",
              SimulatorMode.PHONE,
              SimulatorSessions.Kind.PAGE,
              Tier.OPERATOR,
              null,
            ),
          )
          .session
      if (asksWhileBooting) {
        repeat(500) { if (session.stage != SimulatorStage.BOOTING) Thread.sleep(10) }
        block(runtime, runtime.processes.single())
        assertTrue(session.stage.booting)
        return
      }
      repeat(500) { if (session.stage != SimulatorStage.LIVE) Thread.sleep(10) }
      assertEquals(SimulatorStage.LIVE, session.stage)
      block(runtime, runtime.processes.single())
    }
  }

  fun FakeSimulatorRuntime.answers(count: Int): List<JsonObject> {
    fun now() = commands.map { it.command }.filter { it["cmd"] == JsonPrimitive("genai") }
    repeat(500) { if (now().size < count) Thread.sleep(10) }
    return now()
  }
}
