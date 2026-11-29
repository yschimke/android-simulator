package ee.schimke.composeai.samples.accessibility

import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** UiAutomator's selectors, waits and gestures over the same two screens. */
@RunWith(AndroidJUnit4::class)
class UiAutomatorTest {
  private val device = UiDevice.getInstance(InstrumentationRegistry.getInstrumentation())

  @Test
  fun viewsFormByResourceTextAndDescription() {
    launch<ViewsActivity>().use {
      device.findObject(By.res(PKG, "name")).text = "Grace"
      device.findObject(By.desc("Add item")).click()
      device.findObject(By.desc("Add item")).click()
      device.findObject(By.desc("Remove item")).click()
      assertNotNull(device.wait(Until.findObject(By.text("1 items")), 2_000))
      val gift = device.findObject(By.checkable(true).text("Gift wrap"))
      assertFalse(gift.isChecked)
      gift.click()
      assertTrue(gift.wait(Until.checked(true), 2_000))
      // Theme.Material buttons are all caps, and so is the text a device reports for them.
      device.findObject(By.clazz("android.widget.Button").text("SUBMIT")).click()
      assertNotNull(
        device.wait(Until.findObject(By.text("Submitted 1 for Grace, gift wrapped")), 2_000),
      )
      assertTrue(device.hasObject(By.res(PKG, "title")))
    }
  }

  @Test
  fun composeByTestTagAsResourceId() {
    launch<ComposeActivity>().use {
      val wifi = device.wait(Until.findObject(By.res("wifi")), 2_000)
      assertNotNull(wifi)
      assertFalse(wifi.isChecked)
      wifi.click()
      assertTrue(device.wait(Until.hasObject(By.res("wifi").checked(true)), 2_000))
      device.findObject(By.desc("Volume up")).click()
      device.findObject(By.desc("Volume up")).click()
      assertTrue(device.wait(Until.hasObject(By.text("Volume 7")), 2_000))
      device.findObject(By.text("Reset")).click()
      assertTrue(device.wait(Until.hasObject(By.text("Volume 5")), 2_000))
      assertEquals(false, device.findObject(By.res("wifi")).isChecked)
    }
  }

  @Test
  fun dumpWindowHierarchy() {
    launch<ViewsActivity>().use {
      val out = java.io.ByteArrayOutputStream()
      device.dumpWindowHierarchy(out)
      val xml = out.toString()
      assertTrue(xml, xml.contains("content-desc=\"Add item\""))
      assertTrue(xml, xml.contains("resource-id=\"$PKG:id/submit\""))
    }
  }
}
