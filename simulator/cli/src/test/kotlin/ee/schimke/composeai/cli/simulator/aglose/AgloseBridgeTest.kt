package ee.schimke.composeai.cli.simulator.aglose

import ee.schimke.composeai.cli.simulator.desktop.FrameReader
import java.awt.Color
import java.awt.image.BufferedImage
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.PrintStream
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
