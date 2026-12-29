package ee.schimke.composeai.cli.simulator.aglose

import de.infix.testBalloon.framework.core.testSuite
import java.lang.reflect.Proxy
import kotlin.test.assertContains
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.jsonObject

/** The `bluetooth` command over apksim's, whose answers here are those a build gave. */
val AgloseBluetoothTest by testSuite {
  test("headphones connect, with their name last, and are in the status and an event") {
    val device = PairedDevice()
    val status =
      device.ask(
        """{"op":"connect","address":"a4:c1:38:00:5a:02","name":"Swim;  Buds","battery":70,
          "uuids":["fef0"]}""",
      )
    assertContains(
      device.sent,
      "bluetooth connect A4:C1:38:00:5A:02 uuids=fef0 battery=70 name=Swim; Buds",
    )
    assertEquals(
      """[{"address":"A4:C1:38:00:5A:02","name":"Swim; Buds","bond":"bonded","connected":true,""" +
        """"audio":["a2dp","hfp"],"battery":70}]""",
      status["devices"].toString(),
    )
    assertEquals(
      """{"event":"bluetooth","state":"connected","address":"A4:C1:38:00:5A:02",""" +
        """"name":"Swim; Buds","profiles":["a2dp","hfp"]}""",
      device.events.single().toString(),
    )
    device.ask("""{"op":"disable"}""")
    assertEquals("disconnected", device.events.last().string("state"))
  }

  test("a device without audio, and one that keeps its name") {
    val device = PairedDevice()
    device.ask("""{"op":"connect","address":"$SCALE","profiles":[],"rfcomm":["1101"]}""")
    assertContains(
      device.sent,
      "bluetooth connect $SCALE profiles=none uuids=1101 name=Bluetooth device",
    )
    device.devices = """1 device; $SCALE "Scale" disconnected"""
    device.ask("""{"op":"connect","address":"$SCALE"}""")
    assertContains(device.sent, "bluetooth connect $SCALE name=Scale")
  }

  test("what is connected connects again when the app starts again, as it is now") {
    val device = PairedDevice()
    device.ask("""{"op":"connect","address":"$SCALE","name":"a battery=5 b","battery":70}""")
    device.ask("""{"op":"battery","address":"$SCALE","level":60}""")
    device.sent.clear()
    device.bluetooth.started()
    assertEquals(listOf("bluetooth connect $SCALE battery=60 name=a battery=5 b"), device.sent)
    assertEquals(2, device.feeds, "a feed for each start")
    device.ask("""{"op":"disconnect","address":"$SCALE"}""")
    device.sent.clear()
    device.bluetooth.started()
    assertTrue(device.sent.isEmpty())
  }

  test("serial sockets are events, answered in hex, text or base64") {
    val device = PairedDevice()
    device.ask("""{"op":"connect","address":"$SCALE"}""")
    device.events.clear()
    device.heard("rfcomm write 3 $SCALE $SERIAL 68690a")
    device.heard("rfcomm refused $SCALE $SERIAL")
    device.heard("something else")
    assertEquals(
      listOf(
        """{"event":"rfcomm","op":"write","address":"$SCALE","uuid":"$SERIAL","socket":3,"value":"68690a"}""",
        """{"event":"rfcomm","op":"refused","address":"$SCALE","uuid":"$SERIAL"}""",
      ),
      device.events.map { it.toString() },
    )
    val answer =
      device.ask("""{"op":"rfcomm","address":"$SCALE","socket":3,"value":{"text":"hi"}}""")
    assertEquals("""{"socket":3}""", answer.toString())
    assertEquals("bluetooth rfcomm send $SCALE#3 6869", device.sent.last())
    for (value in listOf("\"0x68 69\"", """{"base64":"aGk="}""", "[104, 105]")) {
      device.ask("""{"op":"rfcomm","address":"$SCALE","value":$value}""")
      assertEquals("bluetooth rfcomm send $SCALE 6869", device.sent.last(), value)
    }
    assertFailsWith<IllegalArgumentException> {
      device.ask("""{"op":"rfcomm","address":"$SCALE","value":"xyz"}""")
    }
  }

  test("a peripheral, a device without Bluetooth and an older build") {
    val device = PairedDevice()
    assertContains(
      assertFailsWith<IllegalArgumentException> { device.ask("""{"op":"advertise"}""") }.message!!,
      "not advertise",
    )
    assertFailsWith<IllegalArgumentException> { device.ask("""{"op":"connect","address":"x"}""") }
    device.devices = null
    assertEquals("[]", device.ask("""{}""")["devices"].toString())
    device.adapter = "none (no android.hardware.bluetooth)"
    assertEquals("""{"present":false,"enabled":false}""", device.ask("{}").toString())
    assertNull(AgloseBluetooth.event("ok rfcommwatch"))
  }
}

private const val SCALE = "00:11:22:33:44:55"
private const val SERIAL = "00001101-0000-1000-8000-00805f9b34fb"

private class PairedDevice {
  val events = mutableListOf<JsonObject>()
  val sent = mutableListOf<String>()
  var adapter = "on (STATE_ON, name Pixel, address 02:00:00:00:00:00)"
  /** apksim's answer to `bluetooth devices`; null for a build that has no such command. */
  var devices: String? = "0 devices"
  var feeds = 0
  lateinit var heard: (String) -> Unit

  private val app =
    object : AgloseApp by unused() {
      override fun command(line: String): String {
        when (line) {
          "bluetooth" -> return adapter
          "bluetooth devices" -> return devices ?: throw AgloseCommandFailed("usage")
          "bluetooth rfcomm" -> return "0 sockets"
        }
        sent += line
        answer(line)
        return "ok (socket 3)"
      }

      override fun rfcomm(heard: (String) -> Unit): AutoCloseable {
        feeds++
        this@PairedDevice.heard = heard
        return AutoCloseable {}
      }
    }

  private fun answer(line: String) {
    val address = line.split(' ').getOrNull(2)
    val name = line.substringAfter(" name=", "Scale")
    val audio = if ("profiles=none" in line) "no profile" else "a2dp hfp"
    val battery = Regex(" battery=(\\d+)").find(line)?.let { ", battery ${it.groupValues[1]}" }
    when {
      line.startsWith("bluetooth connect") ->
        devices = "1 device; $address \"$name\" connected ($audio)${battery ?: ""}"
      line.startsWith("bluetooth disconnect") || line == "bluetooth off" ->
        devices = devices!!.replace(Regex(" connected \\(.*"), " disconnected")
    }
  }

  val bluetooth = AgloseBluetooth({ events += it }) { app }

  fun ask(fields: String) = bluetooth.handle(Json.parseToJsonElement(fields).jsonObject)

  private companion object {
    fun unused() =
      Proxy.newProxyInstance(
        PairedDevice::class.java.classLoader,
        arrayOf(AgloseApp::class.java),
      ) { _, m, _ ->
        error("${m.name} is not used here")
      } as AgloseApp
  }
}
