package ee.schimke.composeai.cli.simulator.browser

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.cli.simulator.desktop.DeviceLink
import java.nio.file.Files
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CopyOnWriteArrayList
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

/** [BrowserBroker] with a fake browser and a device that records what it is sent. */
val BrowserBrokerTest by testSuite {
  testFixture { BrowserBrokerFixture() } asContextForEach
    {
      test("a sign-in page opens, and its redirect is started on the device and closes the tab") {
        assertTrue(broker.onEvent(signIn))
        broker.drain()
        assertEquals(listOf("http://10.0.2.2:8123/auth/authorize"), fake!!.opened)
        fake!!.listener.handBack(1, "rcha://auth-callback?code=c&state=s")
        broker.drain()
        assertEquals(
          json(
            """{"cmd":"startActivity","intent":{"action":"android.intent.action.VIEW",
          "data":"rcha://auth-callback?code=c&state=s",
          "categories":["android.intent.category.BROWSABLE"],"flags":["NEW_TASK"]}}""",
          ),
          sent.single(),
        )
        assertEquals(listOf(1), fake!!.closedTabs)
        assertEquals(listOf("open", "navigate", "return", "closed"), ops())
        val returned = events[2]
        assertEquals(JsonPrimitive("rcha://auth-callback?code=c&state=s"), returned["to"])
        assertEquals(JsonPrimitive(true), returned["ok"])
        assertEquals(JsonPrimitive("returned"), events[3]["reason"])
        assertTrue(
          events.all {
            it["event"] == JsonPrimitive("browser") && it["mode"] == JsonPrimitive("host")
          },
        )
      }

      test("a device page is answered with the hand-back") {
        broker.onEvent(signInPage)
        broker.drain()
        fake!!.listener.handBack(1, "rcha://auth-callback?code=c")
        broker.drain()
        assertEquals(
          json("""{"cmd":"browser","answer":7,"url":"rcha://auth-callback?code=c"}"""),
          sent.single(),
        )
        // Answered: closing the tab after it cancels nothing.
        assertEquals(listOf(1), fake!!.closedTabs)
      }

      test("a device page whose tab closes without a hand-back is cancelled") {
        broker.onEvent(signInPage)
        broker.drain()
        broker.command(json("""{"op":"close"}"""))
        broker.drain()
        assertEquals(json("""{"cmd":"browser","answer":7,"cancel":true}"""), sent.single())
      }

      test("a hand-back the device refuses is reported and the tab stays") {
        refuse = true
        broker.onEvent(signIn)
        broker.drain()
        fake!!.listener.handBack(1, "nothing://handles-this")
        broker.drain()
        assertEquals(listOf("open", "navigate", "return"), ops())
        assertEquals(JsonPrimitive(false), events.last()["ok"])
        assertTrue(fake!!.closedTabs.isEmpty())
      }

      test("other handoffs are not the broker's, and the browser starts only when needed") {
        val dial =
          json(
            """{"event":"handoff","handler":"com.android.dialer",
          "intent":{"action":"android.intent.action.DIAL","data":"tel:1"}}""",
          )
        assertTrue(!broker.onEvent(dial))
        assertEquals(
          false,
          (broker.command(buildJsonObject {})["running"] as JsonPrimitive).content.toBoolean(),
        )
        assertEquals(null, fake)
      }

      test("the browser command works the current tab") {
        broker.onEvent(signIn)
        broker.drain()
        val state = broker.command(json("""{"op":"state"}"""))
        assertEquals(JsonPrimitive(1), state["tab"])
        assertEquals(
          json("""{"tab":1,"url":"http://10.0.2.2:8123/auth/authorize","title":"Title 1"}"""),
          (state["tabs"] as kotlinx.serialization.json.JsonArray).single(),
        )
        broker.command(
          json("""{"op":"fill","selector":"input[name=username]","value":"restore"}"""),
        )
        broker.command(json("""{"op":"click","selector":"text=Log in"}"""))
        assertEquals(
          listOf("fill 1 input[name=username]=restore", "click 1 text=Log in"),
          fake!!.calls,
        )
        assertEquals(
          JsonPrimitive("eval:document.title"),
          broker.command(json("""{"op":"eval","expression":"document.title"}"""))["value"],
        )
        val png = Files.createTempDirectory("browser-shot").resolve("tab.png").toFile()
        val shot =
          broker.command(
            buildJsonObject {
              put("op", "screenshot")
              put("path", png.path)
            },
          )
        assertEquals(png.path, (shot["path"] as JsonPrimitive).content)
        assertEquals(3, png.length())
        png.parentFile.deleteRecursively()
        broker.command(json("""{"op":"close"}"""))
        assertEquals(listOf(1), fake!!.closedTabs)
        assertFailsWith<IllegalStateException> {
          broker.command(json("""{"op":"click","selector":"a"}"""))
        }
        assertFailsWith<IllegalArgumentException> { broker.command(json("""{"op":"dance"}""")) }
      }
    }
}

private class BrowserBrokerFixture {
  val sent = CopyOnWriteArrayList<JsonObject>()

  val events = CopyOnWriteArrayList<JsonObject>()

  var refuse = false

  val device = DeviceLink { command ->
    sent += command
    if (refuse) CompletableFuture.failedFuture(IllegalStateException("no activity handles it"))
    else CompletableFuture.completedFuture(JsonObject(emptyMap()))
  }

  var fake: FakeBrowser? = null

  val broker =
    BrowserBroker(
      device,
      { events += it },
      { listener -> FakeBrowser(listener).also { fake = it } },
    )

  fun json(text: String) = Json.parseToJsonElement(text).jsonObject

  val signIn =
    json(
      """{"event":"handoff","handler":"com.android.browser",
        "intent":{"action":"android.intent.action.VIEW","data":"http://10.0.2.2:8123/auth/authorize"}}""",
    )

  fun ops() = events.map { (it["op"] as JsonPrimitive).content }

  val signInPage =
    json(
      """{"event":"handoff","handler":"com.android.browser","page":7,
        "intent":{"action":"android.intent.action.VIEW","data":"http://10.0.2.2:8123/auth/authorize"}}""",
    )
}

private class FakeBrowser(val listener: BrowserHost.Listener) : BrowserHost {
  val opened = CopyOnWriteArrayList<String>()
  val closedTabs = CopyOnWriteArrayList<Int>()
  val calls = CopyOnWriteArrayList<String>()
  private var next = 0
  private val urls = mutableMapOf<Int, String>()

  override val headless = true
  override val description = "fake"
  override val alive = true

  override fun open(url: String): Int {
    val tab = ++next
    opened += url
    urls[tab] = url
    listener.opened(tab, url, null)
    listener.navigated(tab, url)
    return tab
  }

  override fun tabs() = urls.map { (tab, url) -> BrowserHost.Tab(tab, url, "Title $tab", null) }

  override fun close(tab: Int, reason: String) {
    closedTabs += tab
    urls.remove(tab)
    listener.closed(tab, reason)
  }

  override fun screenshot(tab: Int) = byteArrayOf(1, 2, 3)

  override fun fill(tab: Int, selector: String, value: String, timeoutMs: Long) {
    calls += "fill $tab $selector=$value"
  }

  override fun click(tab: Int, selector: String, timeoutMs: Long) {
    calls += "click $tab $selector"
  }

  override fun eval(tab: Int, expression: String): JsonElement = JsonPrimitive("eval:$expression")

  override fun waitFor(tab: Int, selector: String?, urlContains: String?, timeoutMs: Long) = true

  override fun close() {}
}
