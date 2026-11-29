package ee.schimke.composeai.simulator.testing

import java.io.File
import java.nio.file.Files
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * The client against a real app: `-PsimulatorTestApk=<cadence.apk>`. Plugs in USB headphones with
 * storage, grants their volume through the folder picker, and unplugs them. Skipped without an APK.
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
}
