package ee.schimke.composeai.simulator.testing

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.launch.AppSimulatorApp
import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import ee.schimke.composeai.simulator.launch.AppSimulatorSession
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/** A session answering from a scripted screen, recording every command: no simulator JVM. */
private class FakeSession(private val screen: List<JsonObject>) : AppSimulatorSession {
  val commands = CopyOnWriteArrayList<JsonObject>()
  /** The `--browser` mode the `browser` command answers as; `none` fails, as the simulator's. */
  var browserMode = "none"
  var browserAvailable = true
  override val devices = listOf(AppSimulatorDevice.PHONE)
  override val apps = listOf(AppSimulatorApp(AppSimulatorDevice.PHONE, "fake"))
  override val alive = true

  override fun isRunning(app: AppSimulatorApp) = true

  override fun onScreen(device: AppSimulatorDevice) = apps[0]

  override fun awaitReady(timeoutMillis: Long) = true

  override fun command(app: AppSimulatorApp, command: JsonObject, timeoutMillis: Long) =
    command(app.device, command, timeoutMillis)

  override fun command(
    device: AppSimulatorDevice,
    command: JsonObject,
    timeoutMillis: Long,
  ): JsonElement? {
    commands += command
    val selector = command.filterKeys {
      it in setOf("text", "desc", "textContains", "descContains", "resourceId")
    }
    val matching = screen.filter { node ->
      selector.all { (k, v) -> matches(node, k, v.jsonPrimitive.content) }
    }
    return when (command["cmd"]!!.jsonPrimitive.content) {
      "find" -> buildJsonObject { put("nodes", JsonArray(matching)) }
      "hierarchy" -> buildJsonObject { put("windows", JsonArray(screen)) }
      "tap" -> {
        check(matching.isNotEmpty()) { "no node matches $selector" }
        matching[command["index"]?.jsonPrimitive?.int ?: 0]
      }
      "bluetooth" -> buildJsonObject { put("delivered", 1) }
      "browser" -> browser()
      else -> buildJsonObject {}
    }
  }

  private fun browser(): JsonObject {
    check(browserMode != "none") { "browser on phone: no browser: links are handed off" }
    return buildJsonObject {
      put("mode", browserMode)
      put("tab", 1)
      put("met", true)
      if (browserMode == "device") {
        put(
          "pages",
          JsonArray(listOf(buildJsonObject { put("url", "http://10.0.2.2:8123/auth/authorize") })),
        )
        if (!browserAvailable) {
          put("available", false)
          put("error", "no Chromium")
        }
      }
    }
  }

  private fun matches(node: JsonObject, key: String, value: String): Boolean {
    val text = (node["text"] as? JsonPrimitive)?.content
    val desc = (node["desc"] as? JsonPrimitive)?.content
    if (key == "resourceId") return (node["resourceId"] as? JsonPrimitive)?.content == value
    return when (key) {
      "text" -> text == value
      "desc" -> desc == value
      "textContains" -> text?.contains(value) == true
      else -> desc?.contains(value) == true
    }
  }

  override fun pids() = emptyList<Long>()

  override fun pids(app: AppSimulatorApp) = emptyList<Long>()

  override fun pause() = Unit

  override fun resume() = Unit

  override fun stderrTail(device: AppSimulatorDevice) = emptyList<String>()

  override fun stderrTail(app: AppSimulatorApp) = emptyList<String>()

  override fun close() = Unit
}

private fun node(text: String? = null, desc: String? = null, top: Int, id: String? = null) =
  buildJsonObject {
    if (text != null) put("text", text)
    if (desc != null) put("desc", desc)
    if (id != null) put("resourceId", id)
    put("bounds", JsonArray(listOf(0, top, 10, top + 10).map { JsonPrimitive(it) }))
  }

val SimulatorTest by testSuite {
  testFixture { SimulatorFixture() } asContextForEach
    {
      test("labels resolve to text then description then contained text") {
        assertEquals("Sign in", sim.find("Sign in")[0]["text"]!!.jsonPrimitive.content)
        assertEquals("Settings", sim.find("Settings")[0]["desc"]!!.jsonPrimitive.content)
        assertTrue(sim.find("Live demo server").isNotEmpty())
        assertEquals(emptyList(), sim.find("Nowhere"))
        assertEquals(
          listOf(
            "Sign in",
            "Sign in",
            "Settings",
            "Live demo server · ha-demo",
            "Username",
            "Log in",
          ),
          sim.texts(),
        )
      }

      test("tap index chooses among matches and minus one is the last") {
        sim.tap("Sign in", index = -1, settle = false)
        sim.tap("Settings", settle = false)
        assertEquals(listOf(1, 0), taps().map { it["index"]!!.jsonPrimitive.int })
        assertEquals("Settings", taps()[1]["desc"]!!.jsonPrimitive.content)
      }

      test("display reaches every command a helper sends") {
        sim.tap("Settings", display = 1)
        assertFailsWith<IllegalStateException> {
          sim.scrollTo("Nowhere", maxSwipes = 1, display = 1)
        }
        sim.waitFor("Sign in", display = 1)
        sim.key("DPAD_DOWN", display = 1)
        sim.back(display = 1)
        sim.activity(display = 1)
        val sent = session.commands.toList()
        assertEquals(
          setOf("find", "tap", "wait", "info", "swipe", "key", "back"),
          sent.map { it["cmd"]!!.jsonPrimitive.content }.toSet(),
        )
        assertEquals(emptyList(), sent.filter { it["display"]?.jsonPrimitive?.int != 1 })
      }

      test("without a display commands name none") {
        sim.tap("Settings")
        assertTrue(session.commands.none { "display" in it })
      }

      test("touchpad sends a gesture to the glasses display") {
        sim.touchpad("swipe_forward", display = 1, settle = false)
        sim.touchpad(settle = false)
        val sent = session.commands.filter { it["cmd"]!!.jsonPrimitive.content == "touchpad" }
        assertEquals(
          listOf("swipe_forward", "tap"),
          sent.map { it["gesture"]!!.jsonPrimitive.content },
        )
        assertEquals(1, sent[0]["display"]!!.jsonPrimitive.int)
        assertEquals(null, sent[1]["display"])
      }

      test("a missing label says what is shown") {
        val failure = assertFailsWith<IllegalStateException> { sim.tap("Nowhere", settle = false) }
        assertTrue("Settings" in failure.message!!, failure.message)
        assertFailsWith<IllegalStateException> { sim.waitFor("Nowhere", timeoutMillis = 10) }
      }

      test("events are awaited and play services noise is not an app error") {
        val mark = sim.mark()
        val noise = buildJsonObject {
          put("event", "error")
          put("kind", "startService")
          put("intent", buildJsonObject { put("package", "com.google.android.gms") })
        }
        val real = buildJsonObject {
          put("event", "error")
          put("kind", "startActivity")
        }
        log.add(AppSimulatorDevice.PHONE, noise)
        log.add(AppSimulatorDevice.PHONE, real)
        log.add(
          AppSimulatorDevice.PHONE,
          buildJsonObject {
            put("event", "notification")
            put("key", "1")
          },
        )
        assertEquals(
          "1",
          sim.awaitEvent("notification", since = mark)["key"]!!.jsonPrimitive.content,
        )
        assertEquals(
          listOf("startActivity"),
          sim.appErrors(mark).map { it["kind"]!!.jsonPrimitive.content },
        )
        assertEquals("phone", sim.events.last()["device"]!!.jsonPrimitive.content)
        assertFailsWith<IllegalStateException> {
          sim.awaitEvent("usb", since = mark, timeoutMillis = 10)
        }
      }

      test("a peripheral answers writes with notifications") {
        val rx = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
        val tx = "6e400003-b5a3-f393-e0a9-e50e24dcca9e"
        val radio =
          GattPeripheral(
            sim,
            "c0:ff:ee:00:00:01",
            "Radio",
            services =
              mapOf(
                "6e400001-b5a3-f393-e0a9-e50e24dcca9e" to
                  listOf(Characteristic(rx, "write"), Characteristic(tx, "notify")),
              ),
          )
        val answered = CountDownLatch(1)
        radio.onWrite(rx, replyOn = tx) { frame ->
          answered.countDown()
          listOf(byteArrayOf(5) + frame)
        }
        radio.advertise()
        val advertise = session.commands.single { it["op"]?.jsonPrimitive?.content == "advertise" }
        assertEquals("C0:FF:EE:00:00:01", advertise["address"]!!.jsonPrimitive.content)
        val characteristic =
          advertise["gatt"]!!
            .jsonObject["services"]!!
            .jsonArray[0]
            .jsonObject["characteristics"]!!
            .jsonArray[0]
        assertEquals(rx, characteristic.jsonObject["uuid"]!!.jsonPrimitive.content)

        log.add(
          AppSimulatorDevice.PHONE,
          buildJsonObject {
            put("event", "gatt")
            put("address", "C0:FF:EE:00:00:01")
            put("op", "write")
            put("uuid", rx)
            put("value", "0102")
          },
        )
        assertTrue(answered.await(5, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 5000
        var notify: JsonObject? = null
        while (notify == null && System.currentTimeMillis() < deadline) {
          notify = session.commands.firstOrNull { it["op"]?.jsonPrimitive?.content == "notify" }
          Thread.sleep(20)
        }
        assertEquals("050102", notify!!["value"]!!.jsonPrimitive.content)
        assertEquals(listOf(listOf<Byte>(1, 2)), radio.writes(rx).map { it.toList() })
      }

      test("type text replace asks the simulator to empty the field first") {
        sim.typeText("http://127.0.0.1:8123", replace = true)
        sim.typeText("more")
        val text = sent("text")
        assertEquals("true", text[0]["replace"]!!.jsonPrimitive.content)
        assertEquals(null, text[1]["replace"])
      }

      test("without a browser none is available") {
        val browser = sim.browser()
        assertEquals("none", browser.mode)
        assertFalse(browser.available())
        assertTrue("handed off" in browser.reason!!, browser.reason)
      }

      test("a device browser without chromium is not available and start asks now") {
        session.browserMode = "device"
        val browser = sim.browser()
        assertTrue(browser.available(start = true))
        assertEquals("true", sent("browser").last()["start"]!!.jsonPrimitive.content)
        session.browserAvailable = false
        assertFalse(browser.available())
        assertEquals("no Chromium", browser.reason)
      }

      test("a host browser that failed to start is not available") {
        session.browserMode = "host"
        val browser = sim.browser()
        assertTrue(browser.available())
        log.add(
          AppSimulatorDevice.PHONE,
          event("event" to "browser", "mode" to "host", "op" to "error", "error" to "no Chromium"),
        )
        assertFalse(browser.available())
        assertEquals("no Chromium", browser.reason)
      }

      test("script mode awaits the page and answers or cancels it") {
        session.browserMode = "script"
        val browser = sim.browser()
        val mark = sim.mark()
        log.add(
          AppSimulatorDevice.PHONE,
          event(
            "event" to "browser",
            "mode" to "script",
            "op" to "open",
            "id" to 3,
            "url" to "http://x",
          ),
        )
        val page = browser.awaitOpen(since = mark)
        browser.answer("rcha://auth-callback?code=c", page = page["id"]!!.jsonPrimitive.int)
        browser.cancel()
        val (answer, cancel) = sent("browser").takeLast(2)
        assertEquals("rcha://auth-callback?code=c", answer["url"]!!.jsonPrimitive.content)
        assertEquals(3, answer["answer"]!!.jsonPrimitive.int)
        assertEquals("true", cancel["cancel"]!!.jsonPrimitive.content)
        log.add(
          AppSimulatorDevice.PHONE,
          event("event" to "browser", "mode" to "script", "op" to "return", "to" to "rcha://x"),
        )
        assertEquals("rcha://x", browser.awaitReturn(since = mark)["to"]!!.jsonPrimitive.content)
        assertFailsWith<IllegalStateException> {
          browser.awaitClosed(since = mark, timeoutMillis = 10)
        }
      }

      test("host mode works the tab through the clis browser command") {
        session.browserMode = "host"
        val browser = sim.browser()
        browser.fill("input[name=username]", "restore", tab = 2, timeoutMillis = 5000)
        browser.click("text=Log in")
        assertTrue(browser.waitFor(url = "auth-callback"))
        browser.close()
        val ops = sent("browser").mapNotNull { it["op"]?.jsonPrimitive?.content }
        assertEquals(listOf("fill", "click", "wait", "close"), ops)
        val fill = sent("browser").first { it["op"]?.jsonPrimitive?.content == "fill" }
        assertEquals(2, fill["tab"]!!.jsonPrimitive.int)
        assertEquals(5000, fill["timeoutMs"]!!.jsonPrimitive.int)
        assertEquals("restore", fill["value"]!!.jsonPrimitive.content)
      }

      test("device mode taps and types into the pages nodes") {
        session.browserMode = "device"
        val browser = sim.browser()
        browser.fill("#username", "restore")
        browser.click("text=Log in")
        assertTrue(browser.waitFor(url = "auth/authorize", timeoutMillis = 10))
        assertTrue(browser.waitFor("#username", timeoutMillis = 10))
        assertFalse(browser.waitFor("#otp", timeoutMillis = 10))
        val taps = taps()
        assertEquals("username", taps[0]["resourceId"]!!.jsonPrimitive.content)
        assertEquals("Log in", taps[1]["text"]!!.jsonPrimitive.content)
        assertEquals("true", sent("text").single()["replace"]!!.jsonPrimitive.content)
      }

      test("a peers worker ends with its session") {
        val rx = "6e400002-b5a3-f393-e0a9-e50e24dcca9e"
        repeat(3) { i ->
          val log = EventLog()
          val sim = Simulator(FakeSession(emptyList()), log)
          val address = "A4:C1:38:00:5A:0$i"
          val headset = RfcommPeer(sim, address, "Life$i")
          headset.onData { listOf(it) }
          val radio =
            GattPeripheral(
              sim,
              address,
              "Life$i",
              services =
                mapOf(
                  "6e400001-b5a3-f393-e0a9-e50e24dcca9e" to listOf(Characteristic(rx, "write")),
                ),
            )
          radio.onWrite(rx) { null }
          // Each write starts its peer's worker thread.
          log.add(
            AppSimulatorDevice.PHONE,
            event(
              "event" to "rfcomm",
              "op" to "write",
              "address" to address,
              "socket" to 1,
              "value" to "01",
            ),
          )
          log.add(
            AppSimulatorDevice.PHONE,
            event(
              "event" to "gatt",
              "op" to "write",
              "address" to address,
              "uuid" to rx,
              "value" to "01",
            ),
          )
          val deadline = System.currentTimeMillis() + 5000
          val mine = setOf("rfcomm-Life$i", "gatt-Life$i")
          while (!peerThreads().containsAll(mine) && System.currentTimeMillis() < deadline) {
            Thread.sleep(20)
          }
          assertTrue(peerThreads().containsAll(mine), "${peerThreads()}")
          sim.close()
        }
        val deadline = System.currentTimeMillis() + 5000
        while (peerThreads().isNotEmpty() && System.currentTimeMillis() < deadline) Thread.sleep(20)
        assertEquals(emptyList(), peerThreads())
      }

      test("start takes only the modes a simulator here can run") {
        val failure =
          assertFailsWith<IllegalArgumentException> {
            Simulator.start(java.io.File("app.apk"), browser = "host")
          }
        assertTrue("CLI" in failure.message!!, failure.message)
      }

      test("an rfcomm peer connects and answers each write on its socket in order") {
        val openswim = "0000fef0-0000-1000-8000-00805f9b34fb"
        val address = "A4:C1:38:00:5A:02"
        val headset =
          RfcommPeer(
            sim,
            address.lowercase(),
            "Pool Phones",
            uuids = listOf(openswim.uppercase()),
            battery = 70,
          )
        headset.connect()
        val connect = sent("bluetooth").single()
        assertEquals("connect", connect["op"]!!.jsonPrimitive.content)
        assertEquals(address, connect["address"]!!.jsonPrimitive.content)
        assertEquals(openswim, connect["uuids"]!!.jsonArray[0].jsonPrimitive.content)
        assertEquals(70, connect["battery"]!!.jsonPrimitive.int)

        val answered = CountDownLatch(3)
        headset.onData { frame ->
          answered.countDown()
          listOf(byteArrayOf(0xa5.toByte()) + frame)
        }
        val mark = sim.mark()
        log.add(
          AppSimulatorDevice.PHONE,
          event(
            "event" to "rfcomm",
            "op" to "open",
            "address" to address,
            "uuid" to openswim,
            "socket" to 4,
          ),
        )
        for (value in listOf("01", "02", "03")) {
          log.add(
            AppSimulatorDevice.PHONE,
            event(
              "event" to "rfcomm",
              "op" to "write",
              "address" to address,
              "socket" to 4,
              "value" to value,
            ),
          )
        }
        log.add(
          AppSimulatorDevice.PHONE,
          event(
            "event" to "rfcomm",
            "op" to "write",
            "address" to "00:00:00:00:00:01",
            "socket" to 9,
            "value" to "ff",
          ),
        )
        assertEquals(4, headset.awaitOpen(since = mark))
        assertTrue(answered.await(5, TimeUnit.SECONDS))
        val deadline = System.currentTimeMillis() + 5000
        var written = emptyList<JsonObject>()
        while (written.size < 3 && System.currentTimeMillis() < deadline) {
          written = sent("bluetooth").filter { it["op"]?.jsonPrimitive?.content == "rfcomm" }
          Thread.sleep(20)
        }
        assertEquals(
          listOf("a501", "a502", "a503"),
          written.map { it["value"]!!.jsonPrimitive.content },
        )
        assertEquals(setOf(4), written.map { it["socket"]!!.jsonPrimitive.int }.toSet())
        assertEquals(
          listOf(listOf<Byte>(1), listOf<Byte>(2), listOf<Byte>(3)),
          headset.writes().map { it.toList() },
        )
        assertEquals(mapOf(4 to openswim), headset.sockets.toMap())

        headset.close(4)
        assertEquals("rfcommClose", sent("bluetooth").last()["op"]!!.jsonPrimitive.content)
        log.add(
          AppSimulatorDevice.PHONE,
          event("event" to "rfcomm", "op" to "close", "address" to address, "socket" to 4),
        )
        headset.awaitClosed(4, since = mark)
      }
    }
}

private class SimulatorFixture {
  val session =
    FakeSession(
      listOf(
        node(text = "Sign in", top = 0),
        node(text = "Sign in", top = 20),
        node(desc = "Settings", top = 40),
        node(text = "Live demo server · ha-demo", top = 60),
        node(desc = "Username", top = 80, id = "username"),
        node(text = "Log in", top = 100),
      ),
    )

  val log = EventLog()

  val sim = Simulator(session, log)

  fun taps() = session.commands.filter { it["cmd"]!!.jsonPrimitive.content == "tap" }

  fun sent(name: String) = session.commands.filter { it["cmd"]!!.jsonPrimitive.content == name }

  fun event(vararg fields: Pair<String, Any>) = buildJsonObject {
    for ((k, v) in fields) {
      when (v) {
        is String -> put(k, v)
        is Int -> put(k, v)
        else -> error("$v")
      }
    }
  }

  fun peerThreads(): List<String> =
    Thread.getAllStackTraces()
      .keys
      .filter { it.isAlive }
      .map { it.name }
      .filter { it.startsWith("rfcomm-Life") || it.startsWith("gatt-Life") }
}
