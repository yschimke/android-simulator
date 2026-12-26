package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.PrintStream
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.ConcurrentHashMap
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import org.junit.rules.TemporaryFolder

/** The bridge's `privacy`, on answers that apksim and the inspect plugin gave. */
val AglosePrivacyTest by testSuite {
  testFixture { AglosePrivacyFixture() } closeWith
    {
      end()
      tmp.delete()
    } asContextForEach
    {
      test("a read is listed with whose code made it, and said once though its count grows") {
        start()
        read(1, 1000)
        result("""{"cmd":"privacy","scan":true}""")
        read(5, 1000)
        val read = result("""{"cmd":"privacy","scan":true}""").list("accesses").single()
        assertEquals("5", read.string("count"))
        assertEquals("device_id", read.string("category"))
        assertEquals("Device or other IDs", read.string("dataSafetyCategory"))
        assertEquals("com.appsflyer", read.getValue("sdk").jsonObject.string("id"))
        assertEquals(1, "$output".lines().count { "\"kind\":\"access\"" in it })
      }

      test("marked values are found in requests, the log and files, encoded too") {
        start()
        sent(1, 1000, "https://api.shop.com/a", """{"clip":"CANARY-CLIP-9e4f2a7c"}""")
        log(AgloseApp.LogLine('I', Instant.ofEpochMilli(5), 1, "Shop", "id c4a9f0e1b2d37a8e"))
        val encoded = Base64.getEncoder().encodeToString("c4a9f0e1b2d37a8e".toByteArray())
        data().resolve("id.txt").writeText(encoded)
        val got = result("""{"cmd":"privacy","scan":true}""")
        assertEquals(
          setOf("http clipboard raw", "log android_id raw", "file android_id base64"),
          got
            .list("egress")
            .map { "${it.string("channel")} ${it.string("canaryId")} ${it.string("encoding")}" }
            .toSet(),
        )
        assertEquals(emptyList(), got.list("trackerCalls"))
        // The log and the files stay on the device: only the request counts against a consent.
        assertEquals(
          listOf("api.shop.com"),
          got.list("preConsentViolations").map { it.string("destination") },
        )
      }

      test("what was sent before the consent is told from what came after") {
        start()
        sent(1, 1000, "https://t.appsflyer.com/track")
        val early = result("""{"cmd":"privacy","consentGranted":true,"consentLabel":"Accept"}""")
        assertEquals("Accept", early.string("consentLabel"))
        sent(2, System.currentTimeMillis() + 60_000, "https://graph.facebook.com/x")
        result("""{"cmd":"privacy","scan":true}""")
        sent(3, 1001, "https://stats.shop.com/x")
        val late = result("""{"cmd":"privacy","scan":true}""")
        assertEquals(
          listOf("t.appsflyer.com" to true, "graph.facebook.com" to false),
          late.list("trackerCalls").map { it.string("destination") to it.boolean("beforeConsent") },
        )
        fun violations(more: String) =
          result("""{"cmd":"privacy"$more}""").list("preConsentViolations").map {
            it.string("destination")
          }
        assertEquals(listOf<String?>("t.appsflyer.com"), violations(""))
        assertEquals(emptyList(), violations(""","allowHosts":["appsflyer.com"]"""))
        assertEquals(
          listOf<String?>("t.appsflyer.com", "stats.shop.com"),
          violations(""","extraTrackerHosts":["stats.shop.com"]"""),
        )
        assertEquals(emptyList(), result("""{"cmd":"privacy","clear":true}""").list("trackerCalls"))
      }

      test("a request from before the consent counts though a later one ended first") {
        start()
        result("""{"cmd":"privacy","consentGranted":true}""")
        val body = """{"clip":"CANARY-CLIP-9e4f2a7c"}"""
        sent(1, System.currentTimeMillis() + 60_000, "https://api.shop.com/a", body)
        val after = result("""{"cmd":"privacy","scan":true}""")
        assertEquals(emptyList(), after.list("preConsentViolations"))
        sent(2, 1000, "https://api.shop.com/a", body)
        val late = result("""{"cmd":"privacy","scan":true}""")
        assertEquals(
          listOf("api.shop.com"),
          late.list("preConsentViolations").map { it.string("destination") },
        )
      }

      test("the consent goes with the app's data, and stays without that") {
        start()
        result("""{"cmd":"privacy","consentGranted":true}""")
        result("""{"cmd":"restart"}""")
        assertEquals(true, result("""{"cmd":"privacy"}""").boolean("consentGranted"))
        result("""{"cmd":"restart","clearData":true}""")
        assertEquals(false, result("""{"cmd":"privacy"}""").boolean("consentGranted"))
        sent(1, System.currentTimeMillis(), "https://t.appsflyer.com/track")
        val got = result("""{"cmd":"privacy","scan":true}""")
        assertEquals(1, got.list("preConsentViolations").size)
      }

      test("a request counts though many later ones have pushed it out before the look") {
        start()
        sent(1, 1000, "https://t.appsflyer.com/track?id=c4a9f0e1b2d37a8e")
        val later =
          (2..1200).joinToString(",") {
            """{"id":$it,"t":1001,"method":"GET","url":"https://cdn.shop.com/$it","status":200,"ms":1}"""
          }
        answers["network exchanges 0"] =
          answers.getValue("network exchanges 0").removeSuffix("]") + ",$later]"
        val got = result("""{"cmd":"privacy","scan":true}""")
        assertEquals(listOf("t.appsflyer.com"), got.list("egress").map { it.string("destination") })
        assertEquals(1, got.list("trackerCalls").size)
      }

      test("a tracker that could not be reached is a call to it all the same") {
        start()
        answers["network detail 1"] = """{"id":1,"url":"t.appsflyer.com:443"}"""
        answers["network detail 2"] = """{"id":2,"url":"graph.facebook.com"}"""
        answers["network exchanges 0"] =
          """[{"id":1,"t":1000,"method":"CONNECT","url":"t.appsflyer.com:443","status":0,"ms":1},
        {"id":2,"t":1000,"method":"DNS","url":"graph.facebook.com","status":0,"ms":1}]"""
        assertEquals(
          listOf<String?>("t.appsflyer.com", "graph.facebook.com"),
          result("""{"cmd":"privacy","scan":true}""").list("preConsentViolations").map {
            it.string("destination")
          },
        )
      }

      test("without the marked values it says that it is off, and how to have it") {
        start(canaries = false)
        assertEquals(false, result("""{"cmd":"privacy","scan":true}""").boolean("enabled"))
        assertContains(
          ask("""{"cmd":"privacy","canaries":true}""").string("error")!!,
          AglosePrivacy.FLAG,
        )
      }

      test("a place of the person's own is not said to be marked") {
        start(ownPlace = true)
        val got = result("""{"cmd":"privacy"}""")
        val marked = got.getValue("canaries").jsonObject
        assertEquals(setOf("androidId", "clipboard", "items"), marked.keys)
        assertEquals(
          listOf("android_id", "clipboard"),
          marked.list("items").map { it.string("id") },
        )
        assertContains(got.getValue("limitations").jsonArray.first().toString(), "--location")
      }

      test("a launch marks the place unless one was given") {
        assertTrue("--location" in AglosePrivacy.options(place = false))
        assertTrue("--location" !in AglosePrivacy.options(place = true))
        assertTrue(
          AglosePrivacy.DATA_SLOTS.matches(Regex("[a-z][a-z0-9]{0,15}")),
          "apksim's own rule",
        )
      }
    }
}

private class AglosePrivacyFixture {
  val tmp = TemporaryFolder().apply { create() }

  val answers = ConcurrentHashMap<String, String>()

  val app =
    object : AgloseApp {
      override fun command(line: String): String =
        when {
          answers.containsKey(line) -> answers.getValue(line)
          line.startsWith("network exchanges") -> "[]"
          line == "stats" -> "fps=1 data=${data()} clockAheadMs=0"
          line == "reads" -> """{"on":true,"reads":[]}"""
          line == "reads clear" -> """{"on":true,"reads":[]}""".also { answers.remove("reads") }
          else -> "ok"
        }

      override fun shell(command: List<String>) = "ok"

      override fun info() =
        AgloseApp.Info("com.shop", "com.shop.Main", 37, 800, 1000, 2.0, 0, false, false, 1.0, "en")

      override fun screenshot() = ByteArray(0)

      override fun frames() = throw UnsupportedOperationException()

      override val pid = 1L
      override val exit = CompletableFuture<AgloseApp.Exit>()

      override fun close() {}
    }

  val output = ByteArrayOutputStream()

  lateinit var log: (AgloseApp.LogLine) -> Unit

  lateinit var bridge: AgloseBridge

  fun data() = File(tmp.root, "data").apply { mkdirs() }

  fun start(canaries: Boolean = true, ownPlace: Boolean = false) {
    bridge =
      AgloseBridge(
        launch = { _, _, log ->
          this.log = log
          app
        },
        out = PrintStream(output),
        onAppExit = {},
        inspectNetwork = canaries,
        canaries = canaries,
        ownPlace = ownPlace,
      )
    bridge.start(fresh = true)
  }

  fun end() {
    if (::bridge.isInitialized) bridge.run("".reader().buffered())
  }

  fun ask(request: String) = bridge.reply(Json.parseToJsonElement(request).jsonObject)

  fun result(request: String): JsonObject {
    val answer = ask(request)
    assertEquals(true, answer.boolean("ok"), "$answer")
    return answer.getValue("result").jsonObject
  }

  fun JsonObject.list(name: String) = getValue(name).jsonArray.map { it.jsonObject }

  /** The app's [id]th request, begun [at]. */
  fun sent(id: Int, at: Long, url: String, body: String = "") {
    val bytes = Base64.getEncoder().encodeToString(body.toByteArray())
    answers["network detail $id"] =
      """{"id":$id,"url":"$url","reqHeaders":[["X-Id","1"]],"reqBody":"$bytes"}"""
    answers["network exchanges ${id - 1}"] =
      """[{"id":$id,"t":$at,"method":"POST","url":"$url","status":200,"ms":1}]"""
  }

  fun read(count: Int, at: Long) {
    answers["reads"] =
      """{"on":true,"reads":[{"api":"Secure.getString","data":"device id","detail":"android_id",
        "count":$count,"firstMs":$at,"lastMs":$at,"thread":"main",
        "stack":["android.provider.Settings${'$'}Secure.getString(Settings.java)","com.appsflyer.Id.get(Id.java:3)"]}]}"""
  }
}
