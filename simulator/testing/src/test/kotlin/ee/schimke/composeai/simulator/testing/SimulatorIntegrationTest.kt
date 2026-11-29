package ee.schimke.composeai.simulator.testing

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * The client against a real app: `-PsimulatorTestApk=<cadence.apk>`. Plugs in USB headphones with
 * storage, grants their volume through the folder picker, and unplugs them; plays an OpenSwim
 * headset's RFCOMM control channel. Skipped without an APK.
 */
class SimulatorIntegrationTest {
  private val apk = System.getProperty("simulator.test.apk")

  @get:Rule
  val simulator =
    SimulatorRule(File("build/simulator-test")) {
      assumeTrue("no -PsimulatorTestApk", apk != null)
      Simulator.start(File(apk!!), launcher = true)
    }

  @Test
  fun usbHeadphonesWithStorageArePluggedInGrantedAndUnplugged() {
    val sim = simulator.sim
    val volume = Files.createTempDirectory("swim").toFile()
    sim.permissions("policy" to "grant")
    sim.waitStill()

    sim.command(
      "usb",
      "op" to "attach",
      "vendorId" to "05E3",
      "productId" to "0761",
      "product" to "SWIM PRO",
      "storage" to mapOf("label" to "SWIM PRO", "dir" to volume.path, "uuid" to "1A2B-3C4D"),
    )
    sim.awaitEvent("storage") { it.string("state") == "mounted" }
    sim.tap("Storage")
    sim.waitFor("Your headphones")

    val mark = sim.mark()
    sim.tap("Add a folder", settle = false)
    val pick = sim.awaitEvent("pick", since = mark)
    assertTrue(pick.string("initialUri")!!.endsWith("1A2B-3C4D%3A"), pick.toString())
    sim.command("pick", "answer" to "next")
    sim.waitStill()
    sim.waitFor("USB drive 1A2B-3C4D")

    sim.command("usb", "op" to "detach")
    sim.waitFor("Nothing is plugged in by USB.")
    assertEquals(emptyList(), sim.appErrors())
    sim.screenshot(File("build/simulator-test/cadence-unplugged.png"))
    assertEquals(
      "unmounted",
      sim.events.last { it.string("event") == "storage" }["state"]!!.jsonPrimitive.content,
    )
  }

  /**
   * Cadence's OpenSwim control channel: an [RfcommPeer] headset offering `0xFEF0` answers each
   * request frame with an acknowledgement, so the probe verifies the headset and switching to MP3
   * round-trips.
   */
  @Test
  fun anOpenSwimHeadsetAnswersOverRfcomm() {
    val sim = simulator.sim
    sim.permissions(
      "grant" to
        listOf("android.permission.BLUETOOTH_CONNECT", "android.permission.POST_NOTIFICATIONS"),
    )
    sim.waitStill()
    val headset =
      RfcommPeer(
        sim,
        "A4:C1:38:00:5A:02",
        "Pool Phones",
        uuids = listOf("0000fef0-0000-1000-8000-00805f9b34fb"),
        battery = 70,
      )
    headset.onData { request -> listOf(OpenSwim.acknowledge(request)) }
    sim.tap("Settings")
    sim.tap("Headphone controls", scroll = true)
    sim.back()
    sim.tap("Bluetooth controls")

    val mark = sim.mark()
    headset.connect()
    headset.awaitOpen(since = mark)
    sim.waitFor("Working mode")
    val probed = headset.writes().size
    assertTrue(probed > 0)

    sim.tap("MP3")
    sim.waitFor("Playing from headphone storage", timeoutMillis = 10_000)
    assertTrue(headset.writes().size > probed, "MP3 sent no request")
    assertEquals(emptyList(), sim.appErrors())
  }
}

/** OpenSwim's frames: `a5 5a`, then length, type, payload length and a seeded CRC-16, LE. */
private object OpenSwim {
  fun acknowledge(request: ByteArray): ByteArray {
    val words = ByteBuffer.wrap(request, 12, request.size - 12).order(ByteOrder.LITTLE_ENDIAN)
    val command = List((request.size - 12) / 4) { words.int }.getOrElse(7) { 0 }
    val reply = ByteBuffer.allocate(40).order(ByteOrder.LITTLE_ENDIAN)
    for (word in listOf(1, 32, 2, 4, 1, 3, 4, 0x8000 or command, 4, 0)) reply.putInt(word)
    return frame(reply.array())
  }

  private fun frame(payload: ByteArray): ByteArray {
    val header = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
    header.put(0xa5.toByte()).put(0x5a)
    header.putShort((payload.size + 4).toShort()).putInt(0x101).putShort(payload.size.toShort())
    header.putShort(crc16(payload, 0x7649).toShort())
    return header.array() + payload
  }

  private fun crc16(data: ByteArray, seed: Int): Int {
    var crc = seed
    for (b in data) {
      crc = crc xor (b.toInt() and 0xff)
      repeat(8) { crc = if (crc and 1 != 0) (crc ushr 1) xor 0xA001 else crc ushr 1 }
    }
    return crc and 0xffff
  }
}
