package ee.schimke.composeai.cli.simulator.browser

import com.sun.net.httpserver.HttpServer
import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.chromium.Chromium
import ee.schimke.composeai.chromium.ChromiumFinder
import ee.schimke.composeai.cli.simulator.desktop.DeviceLink
import java.net.InetSocketAddress
import java.util.concurrent.CompletableFuture
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertNotNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.jupiter.api.Assumptions.assumeTrue

/**
 * [BrowserBroker] over a real headless Chromium ([CdpBrowser]) and pages served on loopback: a
 * page's navigation to a custom scheme, by script, by a server's redirect or as an `intent:` link,
 * comes to the device as `startActivity`. Skipped where no Chromium is installed.
 */
val HostBrowserTest by testSuite {
  testFixture { HostBrowserFixture() } closeWith
    {
      stop()
    } asContextForEach
    {
      test("a button that sets location to a custom scheme hands it to the device") {
        broker.onEvent(handoff("$base/button"))
        assertEquals("$base/button", (nextEvent("open")["url"] as JsonPrimitive).content)
        assertEquals(JsonPrimitive(true), command("op" to "wait", "selector" to "#go")["met"])
        command("op" to "click", "selector" to "#go")
        assertEquals("myapp://cb?x=1", startedData())
        assertEquals(JsonPrimitive("myapp://cb?x=1"), nextEvent("return")["to"])
        assertEquals(JsonPrimitive("returned"), nextEvent("closed")["reason"])
      }

      test("a click whose hand-back closes the tab before the mouse is released succeeds") {
        // The page hands back on the press, and the broker closes the tab: the click's release goes
        // to a tab that is gone, which Chromium fails ("Target closed"), as a click on a page that
        // hands back on release can race.
        broker.onEvent(handoff("$base/closes"))
        nextEvent("open")
        command("op" to "click", "selector" to "#go")
        assertEquals("myapp://cb?on=down", startedData())
        assertEquals(JsonPrimitive("returned"), nextEvent("closed")["reason"])
      }

      test("a server's redirect to a custom scheme hands it to the device") {
        broker.onEvent(handoff("$base/redirect"))
        assertEquals("myapp://cb?via=302", startedData())
      }

      test("a popup that redirects at once hands its redirect to the device") {
        broker.onEvent(handoff("$base/popup"))
        nextEvent("open")
        command("op" to "click", "selector" to "#pop")
        // The popup's first navigation is the 302: caught only if the popup waits for its
        // listeners.
        assertEquals("myapp://cb?via=302", startedData())
      }

      test("an intent link is started as the intent it encodes") {
        broker.onEvent(handoff("$base/intent"))
        nextEvent("open")
        command("op" to "click", "selector" to "text=open the app")
        val command =
          assertNotNull(sent.poll(WAIT_S, TimeUnit.SECONDS), "nothing was started; saw ${seen()}")
        val intent = command["intent"] as JsonObject
        assertEquals(JsonPrimitive("myapp://cb?y=2"), intent["data"])
        assertEquals(JsonPrimitive("com.example"), intent["package"])
      }

      test("fill and click reach into shadow roots") {
        broker.onEvent(handoff("$base/shadow"))
        nextEvent("open")
        command(
          "op" to "fill",
          "selector" to "login-form >>> input[name=username]",
          "value" to "restore",
        )
        command("op" to "fill", "selector" to "input[name=password]", "value" to "secret")
        command("op" to "click", "selector" to "text=Log in")
        // The form's submit navigates with what was typed: a hand-back, as an OAuth redirect is.
        assertEquals("myapp://cb?u=restore&p=secret", startedData())
      }

      test("a tab the device refused goes on taking clicks") {
        // A full Chromium that followed the link would show its external-protocol dialog, which no
        // one sees, and the tab would take no pointer input after: the link below would not load.
        refuse = true
        broker.onEvent(handoff("$base/refused"))
        nextEvent("open")
        command("op" to "click", "selector" to "#go")
        assertEquals("myapp://cb?x=1", startedData())
        assertEquals(JsonPrimitive(false), nextEvent("return")["ok"])

        command("op" to "click", "selector" to "#next")
        while (nextEvent("navigate")["url"] != JsonPrimitive("$base/next")) continue
        // And the next hand-back goes through, from the same tab.
        refuse = false
        command("op" to "click", "selector" to "#go")
        assertEquals("myapp://cb?x=2", startedData())
        assertEquals(JsonPrimitive(true), nextEvent("return")["ok"])
        assertEquals(JsonPrimitive("returned"), nextEvent("closed")["reason"])
      }

      test("state, eval and screenshot read the page") {
        broker.onEvent(handoff("$base/button"))
        nextEvent("open")
        command("op" to "wait", "selector" to "#go")
        val state = command("op" to "state")
        val tab = (state["tabs"] as kotlinx.serialization.json.JsonArray).single() as JsonObject
        assertEquals(JsonPrimitive("Button"), tab["title"])
        assertEquals(JsonPrimitive("$base/button"), tab["url"])
        assertEquals(JsonPrimitive(42), command("op" to "eval", "expression" to "6 * 7")["value"])
        val png = kotlin.io.path.createTempFile(suffix = ".png").toFile()
        command("op" to "screenshot", "path" to png.path)
        assertEquals(listOf(0x89, 'P'.code), png.readBytes().take(2).map { it.toInt() and 0xff })
        png.delete()
        command("op" to "close")
        assertEquals(JsonPrimitive("command"), nextEvent("closed")["reason"])
      }
    }
}

private class HostBrowserFixture {
  val server =
    HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0).apply {
      createContext("/") { exchange ->
        val path = exchange.requestURI.path
        if (path == "/redirect") {
          exchange.responseHeaders.add("Location", "myapp://cb?via=302")
          exchange.sendResponseHeaders(302, -1)
          exchange.close()
          return@createContext
        }
        val body = PAGES[path] ?: "<p>missing</p>"
        val bytes = body.toByteArray()
        exchange.responseHeaders.add("Content-Type", "text/html; charset=utf-8")
        exchange.sendResponseHeaders(200, bytes.size.toLong())
        exchange.responseBody.use { it.write(bytes) }
      }
      start()
    }

  val base = "http://127.0.0.1:${server.address.port}"

  val sent = LinkedBlockingQueue<JsonObject>()

  val events = LinkedBlockingQueue<JsonObject>()

  /** The events taken so far, for a failure's message. */
  val seen = mutableListOf<JsonObject>()

  /** What the broker reported, taken or not yet: why a wait ran out. */
  fun seen() = seen + events.toList()

  /** Whether the device refuses what the browser hands it, as when no activity takes the URL. */
  @Volatile var refuse = false

  val device = DeviceLink { command ->
    sent += command
    if (refuse) {
      CompletableFuture.failedFuture(IllegalStateException("no activity takes it"))
    } else {
      CompletableFuture.completedFuture(JsonObject(emptyMap()))
    }
  }

  val broker by lazy {
    val binary = ChromiumFinder.find()
    assumeTrue(binary != null, "needs a Chromium")
    BrowserBroker(device, { events += it }, { CdpBrowser.start(binary!!, headless = true, it) })
  }

  fun stop() {
    runCatching { broker.close() }
    server.stop(0)
  }

  fun handoff(url: String) = buildJsonObject {
    put("event", "handoff")
    put("handler", "com.android.browser")
    put(
      "intent",
      buildJsonObject {
        put("action", "android.intent.action.VIEW")
        put("data", url)
      },
    )
  }

  fun command(vararg pairs: Pair<String, String>) =
    broker.command(buildJsonObject { pairs.forEach { (k, v) -> put(k, v) } })

  fun nextEvent(op: String): JsonObject {
    while (true) {
      val event =
        assertNotNull(events.poll(WAIT_S, TimeUnit.SECONDS), "no $op event; saw ${seen()}")
      seen += event
      if (event["op"] == JsonPrimitive(op)) return event
      if (event["op"] == JsonPrimitive("error")) throw AssertionError("browser error: $event")
    }
  }

  fun startedData(): String {
    val command =
      assertNotNull(sent.poll(WAIT_S, TimeUnit.SECONDS), "nothing was started; saw ${seen()}")
    assertEquals(JsonPrimitive("startActivity"), command["cmd"])
    return ((command["intent"] as JsonObject)["data"] as JsonPrimitive).content
  }
}

/**
 * Longer than [Chromium]'s own start budget (30 s): the first test of a run starts a cold Chromium,
 * which on a busy CI runner can take most of that before any page loads.
 */
private const val WAIT_S = 60L

private val PAGES =
  mapOf(
    "/refused" to
      """<title>Refused</title>
          <button id="go" onclick="location.href='myapp://cb?x=1'">Go</button>
          <a id="next" href="/next">Next</a>""",
    "/next" to
      """<title>Next</title>
          <button id="go" onclick="location.href='myapp://cb?x=2'">Go</button>""",
    "/button" to
      """<title>Button</title>
          <button id="go" onclick="location.href='myapp://cb?x=1'">Go</button>""",
    "/closes" to
      """<title>Closes</title>
          <button id="go" onmousedown="location.href='myapp://cb?on=down'">Done</button>""",
    "/popup" to
      """<title>Popup</title>
          <button id="pop" onclick="window.open('/redirect')">Sign in</button>""",
    "/intent" to
      """<title>Intent</title>
          <a href="intent://cb?y=2#Intent;scheme=myapp;package=com.example;end">open the app</a>""",
    "/shadow" to
      """<title>Shadow</title>
          <login-form></login-form>
          <script>
            customElements.define('login-form', class extends HTMLElement {
              constructor() {
                super();
                const root = this.attachShadow({ mode: 'open' });
                root.innerHTML = '<input name="username"><input name="password" type="password">' +
                  '<button>Log in</button>';
                root.querySelector('button').addEventListener('click', () => {
                  const [u, p] = root.querySelectorAll('input');
                  location.href = 'myapp://cb?u=' + u.value + '&p=' + p.value;
                });
              }
            });
          </script>""",
  )
