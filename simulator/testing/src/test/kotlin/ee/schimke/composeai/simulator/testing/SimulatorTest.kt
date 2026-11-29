package ee.schimke.composeai.simulator.testing

import ee.schimke.composeai.simulator.launch.AppSimulatorApp
import ee.schimke.composeai.simulator.launch.AppSimulatorDevice
import ee.schimke.composeai.simulator.launch.AppSimulatorSession
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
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
      it in setOf("text", "desc", "textContains", "descContains")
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
      else -> buildJsonObject {}
    }
  }

  private fun matches(node: JsonObject, key: String, value: String): Boolean {
    val text = (node["text"] as? JsonPrimitive)?.content
    val desc = (node["desc"] as? JsonPrimitive)?.content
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

private fun node(text: String? = null, desc: String? = null, top: Int) = buildJsonObject {
  if (text != null) put("text", text)
  if (desc != null) put("desc", desc)
  put("bounds", JsonArray(listOf(0, top, 10, top + 10).map { JsonPrimitive(it) }))
}

class SimulatorTest {
  private val session =
    FakeSession(
      listOf(
        node(text = "Sign in", top = 0),
        node(text = "Sign in", top = 20),
        node(desc = "Settings", top = 40),
        node(text = "Live demo server · ha-demo", top = 60),
      ),
    )
  private val log = EventLog()
  private val sim = Simulator(session, log)

  private fun taps() = session.commands.filter { it["cmd"]!!.jsonPrimitive.content == "tap" }

  @Test
  fun labelsResolveToTextThenDescriptionThenContainedText() {
    assertEquals("Sign in", sim.find("Sign in")[0]["text"]!!.jsonPrimitive.content)
    assertEquals("Settings", sim.find("Settings")[0]["desc"]!!.jsonPrimitive.content)
    assertTrue(sim.find("Live demo server").isNotEmpty())
    assertEquals(emptyList(), sim.find("Nowhere"))
    assertEquals(
      listOf("Sign in", "Sign in", "Settings", "Live demo server · ha-demo"),
      sim.texts(),
    )
  }

  @Test
  fun tapIndexChoosesAmongMatchesAndMinusOneIsTheLast() {
    sim.tap("Sign in", index = -1, settle = false)
    sim.tap("Settings", settle = false)
    assertEquals(listOf(1, 0), taps().map { it["index"]!!.jsonPrimitive.int })
    assertEquals("Settings", taps()[1]["desc"]!!.jsonPrimitive.content)
  }

  @Test
  fun displayReachesEveryCommandAHelperSends() {
    sim.tap("Settings", display = 1)
    assertFailsWith<IllegalStateException> { sim.scrollTo("Nowhere", maxSwipes = 1, display = 1) }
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

  @Test
  fun withoutADisplayCommandsNameNone() {
    sim.tap("Settings")
    assertTrue(session.commands.none { "display" in it })
  }

  @Test
  fun touchpadSendsAGestureToTheGlassesDisplay() {
    sim.touchpad("swipe_forward", display = 1, settle = false)
    sim.touchpad(settle = false)
    val sent = session.commands.filter { it["cmd"]!!.jsonPrimitive.content == "touchpad" }
    assertEquals(listOf("swipe_forward", "tap"), sent.map { it["gesture"]!!.jsonPrimitive.content })
    assertEquals(1, sent[0]["display"]!!.jsonPrimitive.int)
    assertEquals(null, sent[1]["display"])
  }

  @Test
  fun aMissingLabelSaysWhatIsShown() {
    val failure = assertFailsWith<IllegalStateException> { sim.tap("Nowhere", settle = false) }
    assertTrue("Settings" in failure.message!!, failure.message)
    assertFailsWith<IllegalStateException> { sim.waitFor("Nowhere", timeoutMillis = 10) }
  }

  @Test
  fun eventsAreAwaitedAndPlayServicesNoiseIsNotAnAppError() {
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
    assertEquals("1", sim.awaitEvent("notification", since = mark)["key"]!!.jsonPrimitive.content)
    assertEquals(
      listOf("startActivity"),
      sim.appErrors(mark).map { it["kind"]!!.jsonPrimitive.content },
    )
    assertEquals("phone", sim.events.last()["device"]!!.jsonPrimitive.content)
    assertFailsWith<IllegalStateException> {
      sim.awaitEvent("usb", since = mark, timeoutMillis = 10)
    }
  }

  @Test
  fun aPeripheralAnswersWritesWithNotifications() {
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
}
