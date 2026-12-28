package ee.schimke.composeai.cli.simulator

import de.infix.testBalloon.framework.core.testSuite
import ee.schimke.composeai.simulator.scenario.BROWSER_DEVICE
import ee.schimke.composeai.simulator.scenario.BROWSER_NONE
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** Which browser a launch gets without `--browser`, and that the flag always wins. */
val BrowserModeTest by testSuite {
  test("a device a person or an agent drives has the device's browser") {
    assertEquals(BROWSER_DEVICE, browserMode(null, desktop = false, unattended = false))
  }

  test("unattended runs and the desktop app hand links off") {
    assertEquals(BROWSER_NONE, browserMode(null, desktop = false, unattended = true))
    // The desktop app's links open in the host's own browser (DesktopBroker).
    assertEquals(BROWSER_NONE, browserMode(null, desktop = true, unattended = false))
  }

  test("the flag wins") {
    assertEquals(BROWSER_NONE, browserMode("none", desktop = false, unattended = false))
    assertEquals(BROWSER_DEVICE, browserMode("device", desktop = false, unattended = true))
    assertEquals("script", browserMode("script", desktop = true, unattended = false))
  }

  test("none and device are modes the flag takes") {
    assertTrue(BROWSER_NONE in BROWSER_MODES)
    assertTrue(BROWSER_DEVICE in BROWSER_MODES)
    assertEquals("app.apk", firstSimulatorPositional(listOf("--browser", "none", "app.apk")))
  }
}
