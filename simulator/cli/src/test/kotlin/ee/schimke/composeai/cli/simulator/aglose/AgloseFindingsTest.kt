package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.PrintStream
import java.time.Instant
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import javax.imageio.ImageIO
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/** The bridge's `findings`, `errors` and `content`, on answers that apksim gave. */
val AgloseFindingsTest by testSuite {
  testFixture { AgloseFindingsFixture() } closeWith
    {
      end()
    } asContextForEach
    {
      test("a scan judges apksim's tree by the simulator's rules") {
        tree(
          "0|android.widget.FrameLayout||v|0,0,800,1000|||",
          "1|android.widget.Button|app:id/go|cv|100,100,140,140|Go||",
          "1|android.view.View||cv|300,300,400,400|||",
          "2|android.widget.TextView|||0,0,0,0|Named by what is not seen||",
          "1|android.view.View||cv|500,300,600,400|||",
          "1|android.widget.TextView||vt|100,500,300,540|A long name||",
          "0|android.widget.FrameLayout||v|200,600,600,900|||",
          "1|android.widget.Button||cdv|220,620,240,640|Off||",
        )
        start()
        assertEquals(emptyList(), result("""{"cmd":"findings","scan":true}""").list("findings"))
        assertTrue("nodes tree all" !in app.sent)
        val found = result("""{"cmd":"findings","enable":["a11y","text"],"scan":true}""")
        assertEquals(
          listOf("a11y.touch-target", "a11y.missing-label", "text.overflow"),
          found.list("findings").map { it.string("id") },
        )
        assertEquals("com.shop.Main", found.list("findings").first().string("activity"))
        assertEquals(
          listOf("a11y.unreachable", "a11y.focus-trap", "a11y.invisible-focus"),
          found.words("unchecked"),
        )
        assertEquals(3, events("finding").size)
        // The same screen has nothing new to say.
        val next = found.int("next")
        assertEquals(
          emptyList(),
          result("""{"cmd":"findings","since":$next,"scan":true}""").list("findings"),
        )
      }

      test("strictMode is asked of apksim, in the simulator's words") {
        app.answers["plugin inspect strictmode"] =
          """{"on":true,"total":2,"violations":[{"type":"DiskReadViolation"}]}"""
        app.answers["plugin inspect strictmode clear"] = """{"on":true,"total":0,"violations":[]}"""
        start()
        val answer = result("""{"cmd":"strictMode"}""")
        assertEquals(setOf("enabled", "total", "violations"), answer.keys)
        assertEquals(true, answer.boolean("enabled"))
        assertEquals(true, result("""{"cmd":"strictMode","op":"clear"}""").boolean("cleared"))
        assertEquals(false, ask("""{"cmd":"strictMode","op":"off"}""").boolean("ok"))
      }

      test("a rule turned on later judges the screen that is already there") {
        tree("0|android.widget.Button|app:id/go|cv|100,100,140,140|Go||")
        start("text")
        // The screen has come to rest and been judged by the rules of the launch.
        val giveUp = System.nanoTime() + 20_000_000_000
        while ("nodes tree all" !in app.sent && System.nanoTime() < giveUp) Thread.sleep(20)
        result("""{"cmd":"findings","enable":"a11y"}""")
        while (events("finding").isEmpty() && System.nanoTime() < giveUp) Thread.sleep(20)
        assertEquals("a11y.touch-target", events("finding").first().string("id"))
      }

      test("a screen is judged by itself once it is still, and once") {
        tree(
          "0|android.widget.FrameLayout||v|0,0,800,1000|||",
          "1|android.view.View||cv|300,300,400,400|||",
        )
        start(rules = "a11y", rulesOff = "a11y.contrast")
        val giveUp = System.nanoTime() + 20_000_000_000
        while (events("finding").isEmpty() && System.nanoTime() < giveUp) Thread.sleep(20)
        assertEquals("a11y.missing-label", events("finding").single().string("id"))
        val polls = app.sent.count { it == "ui rev" }
        while (app.sent.count { it == "ui rev" } < polls + 2 && System.nanoTime() < giveUp) {
          Thread.sleep(20)
        }
        assertEquals(1, app.sent.count { it == "nodes tree all" })
      }

      test("contrast is read from the screenshot") {
        app.picture.createGraphics().run {
          color = Color.WHITE
          fillRect(0, 0, 800, 1000)
          color = Color(0xDDDDDD)
          fillRect(120, 110, 60, 20)
          dispose()
        }
        tree(
          "0|android.widget.FrameLayout||v|0,0,800,1000|||",
          "1|android.widget.TextView||v|100,100,300,140|Pale||",
        )
        start()
        val found = result("""{"cmd":"findings","enable":"a11y.contrast","scan":true}""")
        assertContains(
          found.list("findings").single().string("summary")!!,
          "\"Pale\" has a contrast of",
        )
      }

      test("the bars, the keyboard and the cutout come from the activity's insets") {
        tree(
          "0|android.widget.FrameLayout||v|0,0,800,1000|||",
          "1|android.widget.TextView||v|10,10,200,50|Title||",
          "1|android.widget.TextView||v|400,60,500,90|Hidden||",
          "1|android.widget.EditText||cev|100,700,700,800|typed||",
          "1|android.widget.EditText||cev|100,810,700,900|other||",
        )
        app.answers["insets"] =
          "DecorView Insets{left=0, top=48, right=0, bottom=0} " +
            "ime=Insets{left=0, top=0, right=0, bottom=400} cutout=[390,0][510,100] safe=$NONE; " +
            "PopupDecorView $NONE ime=$NONE; "
        app.answers["ui tree"] =
          """{"windows":[{"focused":true,"bounds":[0,0,800,1000],"children":[
        {"focused":true,"bounds":[0,0,800,1000],"children":[
          {"bounds":[100,700,700,800],"semantics":{"focused":true}},
          {"bounds":[100,810,700,900],"semantics":{}}]}]}]}"""
        start()
        val found = result("""{"cmd":"findings","enable":"e2e","scan":true}""").list("findings")
        assertEquals(
          listOf(
            "e2e.under-system-bar" to "Title",
            "e2e.under-cutout" to "Hidden",
            "e2e.ime-covers-field" to "typed",
          ),
          found.map { it.string("id") to it.getValue("evidence").jsonObject.string("text") },
        )
      }

      test("a crash is a finding and an error, from the log's many lines") {
        start(rules = "crash")
        error(
          "AndroidRuntime",
          "FATAL EXCEPTION: main",
          "Process: com.shop, PID: 9",
          "java.lang.IllegalStateException: no cart",
          "\tat android.os.Handler.dispatchMessage(Handler.java:1)",
          "Caused by: java.io.IOException: gone",
          "\tat com.shop.Cart.load(Cart.kt:12)",
          "\t... 7 more",
        )
        app.exit.complete(AgloseApp.Exit(10, "the app crashed (FATAL EXCEPTION above)"))
        val found = events("finding").single()
        assertEquals(
          "java.lang.IllegalStateException: no cart (in com.shop.Cart.load(Cart.kt:12))",
          found.string("summary"),
        )
        assertNull(found["activity"])
        val error = result("""{"cmd":"errors"}""").list("errors").single()
        assertEquals("uncaught", error.string("area"))
        assertEquals(
          "java.lang.IllegalStateException: no cart (thread main)",
          error.string("message"),
        )
      }

      test("a hang that ended the app is one too") {
        start(rules = "anr")
        val why = "the main thread did not answer for 5040 ms (--anr-timeout 5)"
        app.exit.complete(AgloseApp.Exit(11, why))
        assertEquals(why, events("finding").single().string("summary"))
        assertEquals(why, result("""{"cmd":"errors"}""").list("errors").single().string("message"))
      }

      test("errors are the app's, apksim's and the network's, counted") {
        start()
        app.answers["gaps"] =
          "android.a.B.nativeC(J[I)J: x8; android.a.D.e()V: x1 (87 baseline natives not counted)"
        app.answers["network failures"] =
          "5 failed: a.test:443 connect failed | GET http://b/: 500 | a.test:443 connect failed"
        repeat(2) {
          error("Shop", "no stock", "java.io.IOException: x", "\tat com.shop.A.b(A.kt:1)")
        }
        error("Shop", "another", "line")
        log(AgloseApp.LogLine('W', Instant.now(), 7, "Shop", "only a warning"))
        val report = result("""{"cmd":"errors","max":4}""")
        assertEquals(
          """[["simulator","gap","android.a.B.nativeC(J[I)J","8"],""" +
            """["simulator","gap","android.a.D.e()V","1"],""" +
            """["network","request","a.test:443 connect failed","2"],""" +
            """["network","request","GET http://b/: 500","1"]]""",
          report.list("errors").joinToString(",", "[", "]") { error ->
            error.values.joinToString(",", "[", "]") { "\"${it.jsonPrimitive.content}\"" }
          },
        )
        assertEquals("""{"simulator":2,"network":2,"app":3}""", report["counts"].toString())
        assertEquals(true, report.boolean("truncated"))
        assertEquals(2, report.int("dropped"))
        assertContains(
          report.words("summary"),
          "  [app] Shop: no stock: java.io.IOException: x (×2)",
        )

        app.answers["network failures"] = "0 failed"
        result("""{"cmd":"errors","op":"clear"}""")
        assertContains(app.sent, "network failures clear")
        app.answers["gaps"] = app.answers.getValue("gaps").replace("x8", "x9")
        val since = result("""{"cmd":"errors"}""").list("errors").single()
        assertEquals(1, since.int("count"))
      }

      test("content asks apksim's own, and gives cells as text") {
        start()
        val args = Base64.getEncoder().encodeToString("""["1"]""".toByteArray())
        val query =
          "plugin app-data content query content://n/a%20b columns=_id:t where=_id%20=%20? args=$args sort=t%20DESC"
        app.answers["$query limit=50"] =
          """{"count":2,"columns":["_id","t","b"],"rows":[[1,0.5,{"base64":"AA=="}],[2,null,"x"]]}"""
        val asked =
          """"uri":"content://n/a b","projection":["_id","t"],"selection":"_id = ?","args":["1"],"sort":"t DESC""""
        for (cmd in listOf("content", "query")) {
          assertEquals(
            """[["1","0.5","<blob>"],["2",null,"x"]]""",
            result("""{"cmd":"$cmd",$asked}""")["rows"].toString(),
          )
        }
        val values =
          """{"a":{"type":"int","value":"3"},"b":{"type":"string","value":"4"},"c":true,"d":{"type":"null"}}"""
        result("""{"cmd":"content","op":"insert","uri":"content://n/a","values":$values}""")
        assertEquals(
          """{"a":3,"b":"4","c":true,"d":null}""",
          String(Base64.getDecoder().decode(app.sent.last().substringAfter("values="))),
        )
        assertContains("${ask("""{"cmd":"content"}""")}", "`uri` is required")
        assertContains(
          "${ask("""{"cmd":"content","op":"drop","uri":"content://n"}""")}",
          "not drop",
        )
        assertContains(
          "${ask("""{"cmd":"content","op":"delete","uri":"content://n","limit":1}""")}",
          "delete takes no limit",
        )
        assertContains(
          "${ask("""{"cmd":"content","op":"insert","uri":"content://n","values":{"a":{"type":"int","value":"x"}}}""")}",
          "a is no int: x",
        )
      }
    }
}

private class AgloseFindingsFixture {
  val app = AgloseFindingsFakeApp()

  val output = ByteArrayOutputStream()

  lateinit var log: (AgloseApp.LogLine) -> Unit

  lateinit var bridge: AgloseBridge

  fun start(rules: String? = null, rulesOff: String? = null) {
    bridge =
      AgloseBridge(
        launch = { _, _, log ->
          this.log = log
          app
        },
        out = PrintStream(output),
        onAppExit = {},
        rules = rules,
        rulesOff = rulesOff,
      )
    bridge.start(fresh = true)
  }

  fun end() {
    // Ends the thread that looks at the screen.
    bridge.run("".reader().buffered())
  }

  fun ask(request: String): JsonObject = bridge.reply(Json.parseToJsonElement(request).jsonObject)

  fun result(request: String): JsonObject {
    val answer = ask(request)
    assertEquals(true, answer.boolean("ok"), "$answer")
    return answer.getValue("result").jsonObject
  }

  fun JsonObject.list(name: String) = getValue(name).jsonArray.map { it.jsonObject }

  fun JsonObject.words(name: String) =
    this[name]?.jsonArray.orEmpty().map { it.jsonPrimitive.content }

  fun events(name: String) =
    "$output"
      .lines()
      .filter(String::isNotBlank)
      .map { Json.parseToJsonElement(it).jsonObject }
      .filter { it.string("event") == name }

  /** Records of `nodes tree all`: depth, class, id, flags, bounds, text, description, hint. */
  fun tree(vararg nodes: String) {
    app.answers["nodes tree all"] = nodes.joinToString("") { it.replace('|', '\t') + "\u001e" }
  }

  fun error(tag: String, vararg lines: String) = lines.forEach {
    log(AgloseApp.LogLine('E', Instant.now(), 7, tag, it))
  }
}

private class AgloseFindingsFakeApp : AgloseApp {
  val sent = CopyOnWriteArrayList<String>()
  val answers =
    mutableMapOf(
      "ui rev" to """{"rev":1}""",
      "gaps" to "no unshadowed framework natives called outside the baseline (87 not counted)",
      "network failures" to "0 failed",
      "insets" to "DecorView $NONE ime=$NONE; ",
    )
  var picture = BufferedImage(800, 1000, BufferedImage.TYPE_INT_ARGB)

  override fun command(line: String): String {
    sent += line
    return answers[line] ?: if (line.startsWith("plugin app-data content")) "{}" else "ok"
  }

  override fun shell(command: List<String>) = "ok"

  override fun info() =
    AgloseApp.Info("com.shop", "com.shop.Main", 37, 800, 1000, 2.0, 0, false, false, 1.0, "en-US")

  override fun screenshot(): ByteArray =
    ByteArrayOutputStream().also { ImageIO.write(picture, "png", it) }.toByteArray()

  override fun frames() = throw UnsupportedOperationException()

  override val pid = 1L
  override val exit = CompletableFuture<AgloseApp.Exit>()

  override fun close() {}
}

private const val NONE = "Insets{left=0, top=0, right=0, bottom=0}"
