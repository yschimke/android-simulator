package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.FrameReader
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
import java.util.Base64
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import javax.imageio.ImageIO
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** [AgloseBridge] over a stand-in whose answers are apksim's own, recorded from a run. */
class AgloseBridgeTest {
  @get:Rule val tmp = TemporaryFolder()

  private class FakeApp : AgloseApp {
    val sent = mutableListOf<String>()
    val pictures = LinkedBlockingQueue<AgloseFrames.Frame>()
    var closed = false
    val answers = mutableMapOf<String, String>()

    override fun command(line: String): String {
      sent += line
      return when {
        line == "ping" -> "pong"
        line == "ui tree" ->
          """{"display":{"width":822,"height":1782,"density":2},"activity":"app.Main","windows":[]}"""
        line.startsWith("ui find enabled=true") ->
          """{"count":5,"nodes":[
            {"id":"v1","bounds":[0,0,822,1782],"role":"FrameLayout","clickable":false,"enabled":true},
            {"id":"c4","bounds":[168,1668,264,1716],"text":"Item 7","role":"TextView","clickable":false,"enabled":true,"offscreen":true},
            {"id":"c1","bounds":[32,552,790,664],"role":"EditText","text":"hello","resId":"app:id/q","clickable":true,"enabled":true,"field":true},
            {"id":"c2","bounds":[168,828,264,876],"text":"Item 1","role":"TextView","clickable":false,"enabled":true,"field":false},
            {"id":"c3","bounds":[0,2000,10,2010],"text":"Below","role":"TextView","clickable":false,"enabled":true,"offscreen":true}]}"""
        line.startsWith("ui find enabled=false") -> """{"count":0,"nodes":[]}"""
        line == "key NOPE" -> "unknown key: NOPE"
        line in answers -> answers.getValue(line)
        line.startsWith("settle") -> "error: not settled in 3000 ms: a frame is wanted"
        else -> "ok"
      }
    }

    override fun screenshot() = ByteArray(0)

    override fun frames() =
      object : AgloseFrames {
        override fun next(timeoutMs: Long): AgloseFrames.Frame? {
          if (closed) throw IOException("the app has ended")
          return pictures.poll(timeoutMs, TimeUnit.MILLISECONDS)
        }

        override fun close() {}
      }

    override val exit = CompletableFuture<AgloseApp.Exit>()

    override fun close() {
      closed = true
      exit.complete(AgloseApp.Exit(0, "quit command"))
    }
  }

  private val apps = mutableListOf<Pair<FakeApp, Boolean>>()
  private val exits = mutableListOf<Int>()
  private val output = ByteArrayOutputStream()
  private val bridge =
    AgloseBridge(
      launch = { fresh -> FakeApp().also { apps += it to fresh } },
      out = PrintStream(output),
      onAppExit = { exits += it },
    )

  private fun lines(): List<JsonObject> =
    output.toString().lines().filter(String::isNotBlank).map {
      Json.parseToJsonElement(it).jsonObject
    }

  private fun reply(request: String) = bridge.reply(Json.parseToJsonElement(request).jsonObject)

  @Test
  fun `ready says the display in dp and pixels`() {
    bridge.start(fresh = true)
    val ready = lines().single()
    assertEquals("ready", ready["event"]?.jsonPrimitive?.content)
    val display = ready.getValue("display").jsonObject
    assertEquals("320", display["densityDpi"]?.jsonPrimitive?.content)
    assertEquals("411", display["widthDp"]?.jsonPrimitive?.content)
    assertTrue(apps.single().second)
  }

  @Test
  fun `a selector taps the center of its node, and nodes off the display are left out`() {
    bridge.start(fresh = false)
    reply("""{"cmd":"tap","text":"Item 1"}""")
    assertEquals("tap 216 852", apps.single().first.sent.last())
    val nodes = reply("""{"cmd":"hierarchy"}""").toString()
    assertTrue(
      "Item 1" in nodes && "Item 7" in nodes && "app:id/q" in nodes && "Below" !in nodes,
      nodes,
    )
    val missing = reply("""{"id":7,"cmd":"tap","text":"Below"}""")
    assertEquals("7", missing["id"]?.jsonPrimitive?.content)
    assertEquals("false", missing["ok"]?.jsonPrimitive?.content)
  }

  @Test
  fun `text is typed a line at a time, replacing what was there when asked`() {
    bridge.start(fresh = false)
    val app = apps.single().first
    app.sent.clear()
    reply("""{"cmd":"text","text":"a b\nc","replace":true}""")
    assertEquals(listOf("key A 1 ctrl", "key DEL", "type a b", "key ENTER", "type c"), app.sent)
  }

  @Test
  fun `an answer that says it failed is an error, as is a field this backend does not take`() {
    bridge.start(fresh = false)
    fun error(request: String) = reply(request)["error"]?.jsonPrimitive?.content.orEmpty()
    assertTrue("unknown key" in error("""{"cmd":"key","key":"NOPE"}"""))
    assertTrue("holdMs" in error("""{"cmd":"swipe","x1":1,"y1":1,"x2":1,"y2":1,"holdMs":5}"""))
    assertTrue("aglose backend supports" in error("""{"cmd":"clock"}"""))
    val wait = reply("""{"cmd":"wait","until":"still"}""").getValue("result").jsonObject
    assertEquals("false", wait["still"]?.jsonPrimitive?.content)
  }

  @Test
  fun `a resize takes a density by name or number, and refuses one it does not know`() {
    bridge.start(fresh = false)
    val app = apps.single().first
    fun resize(density: String) =
      reply("""{"cmd":"resize","widthDp":400,"heightDp":800,"density":"$density"}""")
    resize("hdpi")
    assertEquals("device 400x800@1.5", app.sent.last())
    resize("320dpi")
    assertEquals("device 400x800@2.0", app.sent.last())
    assertEquals("false", resize("nodpi")["ok"]?.jsonPrimitive?.content)
    assertEquals("device 400x800@2.0", app.sent.last())
  }

  private fun result(request: String) = reply(request).getValue("result").toString()

  private fun error(request: String) = reply(request)["error"]?.jsonPrimitive?.content.orEmpty()

  @Test
  fun `a location is checked, set and read back, and a stopped route stays where it was`() {
    bridge.start(fresh = false)
    val app = apps.single().first
    app.answers["location"] = "48.850000, 2.350000"
    app.answers["location run"] = "moving: 73 points, 1676 s a loop"
    assertEquals(
      """{"lat":48.85,"lng":2.35}""",
      result("""{"cmd":"location","lat":48.85,"lng":2.35}"""),
    )
    assertTrue("location 48.85 2.35" in app.sent)
    result("""{"cmd":"location","route":"run"}""")
    assertTrue("location run" in app.sent)
    app.sent.clear()
    result("""{"cmd":"location","op":"stop"}""")
    assertEquals(listOf("location", "location 48.85 2.35", "location"), app.sent)
    app.answers["location bike"] = "a route needs at least two points"
    assertTrue("two points" in error("""{"cmd":"location","route":"bike"}"""))
    assertTrue("-90 to 90" in error("""{"cmd":"location","lat":999,"lng":5}"""))
    assertTrue("place" in error("""{"cmd":"location","place":"Paris"}"""))
  }

  @Test
  fun `a network mode sets both radios, and comes back online first`() {
    bridge.start(fresh = false)
    val app = apps.single().first
    app.answers["network"] =
      "network: live, offline; wifi on, not connected (offline), -50 dBm (level 4 of 4); mobile data off"
    val offline = result("""{"cmd":"network"}""")
    assertTrue(
      """"mode":"offline","wifi":true,"data":false,"connected":false""" in offline,
      offline,
    )
    app.sent.clear()
    result("""{"cmd":"network","mode":"cellular"}""")
    assertEquals(
      listOf("network", "network online", "network wifi off", "network cellular on", "network"),
      app.sent,
    )
    app.answers["network"] =
      "network: live, online; wifi off; mobile data on, connected (LTE), the default network"
    val cellular = result("""{"cmd":"network"}""")
    assertTrue(""""default":"cellular","metered":true""" in cellular, cellular)
    app.sent.clear()
    assertTrue("not both" in error("""{"cmd":"network","latencyMs":200,"kbps":500}"""))
    assertEquals(emptyList(), app.sent)
  }

  @Test
  fun `sensors are read back by type, and a heart rate needs a sensor for it`() {
    bridge.start(fresh = false)
    val app = apps.single().first
    app.answers["sensor"] =
      "sensors: 2, listeners: 0, events: 0; steps: 10.00  [Step Counter, type 19, on-change, 0 listeners, 0 events]"
    assertTrue(""""steps":10""" in result("""{"cmd":"health","steps":10}"""))
    assertTrue("no heart-rate sensor" in error("""{"cmd":"health","heartRate":80}"""))
    app.answers["sensor"] += "; heart-rate: 81.00  [Heart rate, type 21, on-change, 0 listeners]"
    assertTrue(""""heartRate":81""" in result("""{"cmd":"health","heartRate":81}"""))
    result("""{"cmd":"rotary","delta":-3}""")
    assertEquals("rotary 3.0 1 20", app.sent.last())
  }

  @Test
  fun `a language and night mode are qualifiers, a shape is not`() {
    bridge.start(fresh = false)
    val app = apps.single().first
    app.sent.clear()
    result("""{"cmd":"qualifiers","value":"+fr-rFR-night"}""")
    assertEquals(listOf("locale fr-FR", "appearance dark"), app.sent.take(2))
    app.sent.clear()
    assertTrue("not land" in error("""{"cmd":"qualifiers","value":"+land"}"""))
    assertEquals(emptyList(), app.sent)
  }

  @Test
  fun `permissions, jobs, alarms and activities are read from apksim's lines`() {
    bridge.start(fresh = false)
    val app = apps.single().first
    app.answers["permission"] =
      "waiting: ACCESS_FINE_LOCATION; granted: CAMERA, health.READ_STEPS, app.OWN"
    val permissions = result("""{"cmd":"permissions"}""")
    for (name in
      listOf(
        "android.permission.ACCESS_FINE_LOCATION",
        "android.permission.CAMERA",
        "android.permission.health.READ_STEPS",
        "app.OWN",
      )) assertTrue(""""$name"""" in permissions, permissions)
    app.answers["jobs"] =
      "7: app/.Sync every 900 s (waits for charging/idle) ; 8: app/.Once running"
    val jobs = result("""{"cmd":"jobs"}""")
    assertTrue(""""jobId":7""" in jobs && """"intervalMs":900000""" in jobs, jobs)
    assertTrue(""""jobId":8""" in jobs, jobs)
    assertTrue(""""waitingFor":"charging/idle"""" in jobs && """"waitingFor":null""" in jobs, jobs)
    app.answers["alarms"] = "type 3 at 1500 ; type 0 at 99 every 60 ms"
    val alarms = result("""{"cmd":"alarms"}""")
    assertTrue("ELAPSED_REALTIME" in alarms && """"intervalMs":60""" in alarms, alarms)
    app.answers["stack"] = "app.Detail=resumed; app.Main=stopped"
    assertEquals(
      """{"activities":[{"state":"resumed","activity":"app.Detail"},{"state":"stopped","activity":"app.Main"}]}""",
      result("""{"cmd":"activities"}"""),
    )
    app.answers["permission allow"] = "no permission request is waiting"
    assertTrue("no permission" in error("""{"cmd":"permissions","answer":"grant"}"""))
  }

  @Test
  fun `a notification's buttons count from one`() {
    bridge.start(fresh = false)
    val app = apps.single().first
    val list = """[{"key":"k","title":"Trip","icon":"aWNvbg=="}]"""
    app.answers["notifications shell"] = Base64.getEncoder().encodeToString(list.toByteArray())
    assertEquals(
      """{"notifications":[{"key":"k","title":"Trip"}]}""",
      result("""{"cmd":"notifications"}"""),
    )
    result("""{"cmd":"notification","key":"k","op":"action","index":0}""")
    assertEquals("notifications action k 1", app.sent.last())
  }

  @Test
  fun `a restart is not the app exiting, but the app ending by itself is`() {
    bridge.start(fresh = false)
    reply("""{"cmd":"restart","keepData":false}""")
    assertEquals(listOf(false, true), apps.map { it.second })
    assertTrue(apps.first().first.closed)
    assertEquals(emptyList(), exits)
    apps.last().first.exit.complete(AgloseApp.Exit(10, "the app crashed"))
    assertEquals(listOf(10), exits)
    assertEquals("exit", lines().last()["event"]?.jsonPrimitive?.content)
  }

  @Test
  fun `live frames reach the desktop window's reader, at each size`() {
    val app = FakeApp()
    val file = File(tmp.root, "frames")
    FramePump(app, file) {}
      .use {
        FrameReader(file).use { reader ->
          for ((width, height) in listOf(16 to 32, 64 to 48)) {
            app.pictures += AgloseFrames.Frame(jpeg(width, height), nowMicros())
            val deadline = System.nanoTime() + 10_000_000_000
            var frame: FrameReader.Frame? = null
            while (frame == null && System.nanoTime() < deadline) {
              frame = reader.read()
              Thread.sleep(2)
            }
            val image = assertNotNull(frame).image
            assertEquals(width to height, image.width to image.height)
            val color = Color(image.getRGB(width / 2, height / 2))
            assertTrue(color.red > 200 && color.green < 60 && color.blue < 60, "$color")
            assertTrue(System.nanoTime() - frame.capturedNanos in 0..10_000_000_000)
          }
        }
      }
  }

  private fun nowMicros() =
    java.time.Instant.now().let { it.epochSecond * 1_000_000 + it.nano / 1_000 }

  private fun jpeg(width: Int, height: Int): ByteArray {
    val image = BufferedImage(width, height, BufferedImage.TYPE_INT_RGB)
    image.createGraphics().apply {
      color = Color.RED
      fillRect(0, 0, width, height)
      dispose()
    }
    return ByteArrayOutputStream().also { ImageIO.write(image, "jpg", it) }.toByteArray()
  }
}
