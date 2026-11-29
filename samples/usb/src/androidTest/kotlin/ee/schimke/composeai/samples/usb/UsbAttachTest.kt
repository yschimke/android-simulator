package ee.schimke.composeai.samples.usb

import android.hardware.usb.UsbManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithText
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ee.schimke.simulator.device.SimulatorDevice
import org.junit.Assert.assertEquals
import org.junit.FixMethodOrder
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.junit.runners.MethodSorters

/**
 * Plugs USB devices into the simulated phone while the app is on screen, through [SimulatorDevice],
 * and checks the app sees them come and go. Each test starts with nothing plugged in: the rule
 * unplugs what a test left attached, which the second test (by name) checks after the first leaves
 * two devices plugged in.
 */
@RunWith(AndroidJUnit4::class)
@FixMethodOrder(MethodSorters.NAME_ASCENDING)
class UsbAttachTest {
  @get:Rule(order = 0) val device = SimulatorDevice()
  @get:Rule(order = 1) val compose = createAndroidComposeRule<MainActivity>()

  private fun waitForText(text: String) =
    compose.waitUntil(5_000) { compose.onAllNodesWithText(text).fetchSemanticsNodes().isNotEmpty() }

  @Test
  fun showsADeviceAttachedMidTest() {
    compose.onNodeWithText("No USB devices").assertIsDisplayed()

    val name =
      device.usb.attach(
        vendorId = 0x0781,
        productId = 0x5581,
        manufacturer = "SanDisk",
        product = "Ultra Fit",
      )

    waitForText("Ultra Fit attached")
    compose.onNodeWithText("Ultra Fit").assertIsDisplayed()
    compose.onNodeWithText("0781:5581").assertIsDisplayed()
    compose.onNodeWithText(name).assertIsDisplayed()
    val usb =
      InstrumentationRegistry.getInstrumentation()
        .targetContext
        .getSystemService(UsbManager::class.java)
    assertEquals(setOf(name), usb.deviceList.keys)

    device.usb.detach(name)

    waitForText("Ultra Fit detached")
    compose.onNodeWithText("No USB devices").assertIsDisplayed()
  }

  @Test
  fun listsEveryAttachedDevice() {
    compose.onNodeWithText("No USB devices").assertIsDisplayed()

    device.usb.attach(vendorId = 0x05E3, productId = 0x0761, storage = "SWIM PRO")
    device.usb.attach(vendorId = 0x046D, productId = 0xC52B, product = "Unifying Receiver")

    waitForText("Unifying Receiver attached")
    // A mass-storage device is named by its volume's label.
    compose.onNodeWithText("SWIM PRO").assertIsDisplayed()
    compose.onNodeWithText("05E3:0761").assertIsDisplayed()
    compose.onNodeWithText("046D:C52B").assertIsDisplayed()
    // Left attached: the rule unplugs both after the test.
  }
}
