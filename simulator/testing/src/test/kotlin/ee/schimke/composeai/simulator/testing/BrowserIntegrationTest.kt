package ee.schimke.composeai.simulator.testing

import java.io.File
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test

/**
 * The browser helper against a real app's sign-in: `-PsimulatorTestBrowserApk=<terrazzo.apk>`
 * (`ee.schimke.harc`). In `script` mode no server is needed: the test replaces the pre-filled
 * server URL, taps Connect, sees the authorize page open and backs out of it. Skipped without an
 * APK.
 */
class BrowserIntegrationTest {
  private val apk = System.getProperty("simulator.test.browserApk")

  @get:Rule
  val simulator =
    SimulatorRule(File("build/simulator-test")) {
      assumeTrue("no -PsimulatorTestBrowserApk", apk != null)
      Simulator.start(File(apk!!), browser = "script")
    }

  @Test
  fun theSignInPageOpensInTheBrowserAndBackingOutCancelsIt() {
    val sim = simulator.sim
    val browser = sim.browser()
    assertEquals("script", browser.mode)
    assertTrue(browser.available())
    sim.permissions("policy" to "grant")
    sim.waitStill()

    sim.tap("http://homeassistant:8123")
    assertEquals("keys", sim.typeText("http://127.0.0.1:8123", replace = true).string("cleared"))
    sim.waitStill()
    sim.waitFor("http://127.0.0.1:8123")

    val mark = sim.mark()
    sim.tap("Connect")
    val page = browser.awaitOpen(since = mark)
    assertTrue(page.string("url")!!.startsWith("http://127.0.0.1:8123/auth/authorize?"), "$page")
    browser.cancel()
    browser.awaitClosed(since = mark)
    sim.waitFor("User cancelled")
    assertEquals(emptyList(), sim.appErrors())
  }
}
