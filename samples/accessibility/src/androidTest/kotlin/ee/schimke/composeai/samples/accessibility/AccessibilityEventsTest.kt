package ee.schimke.composeai.samples.accessibility

import android.view.accessibility.AccessibilityEvent
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.uiautomator.By
import androidx.test.uiautomator.Direction
import androidx.test.uiautomator.UiDevice
import androidx.test.uiautomator.Until
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * What a device's views send once UiAutomation has turned accessibility on, and the UiAutomator
 * calls that wait for those events: a new window after a click, a scroll that reached the end.
 */
@RunWith(AndroidJUnit4::class)
class AccessibilityEventsTest {
  private val instrumentation = InstrumentationRegistry.getInstrumentation()
  private val ui = instrumentation.uiAutomation
  private val device = UiDevice.getInstance(instrumentation)

  @Test
  fun clickSendsViewClicked() {
    launch<ViewsActivity>().use {
      val add = ui.rootInActiveWindow!!.findAccessibilityNodeInfosByViewId("$PKG:id/add").single()
      val event =
        ui.executeAndWaitForEvent(
          { add.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) },
          { it.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED },
          2_000,
        )
      assertEquals("android.widget.ImageButton", event.className)
      assertEquals(PKG, event.packageName)
    }
  }

  @Test
  fun liveRegionChangeIsAnnounced() {
    launch<ViewsActivity>().use {
      val add = ui.rootInActiveWindow!!.findAccessibilityNodeInfosByViewId("$PKG:id/add").single()
      val event =
        ui.executeAndWaitForEvent(
          { add.performAction(android.view.accessibility.AccessibilityNodeInfo.ACTION_CLICK) },
          {
            it.eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED &&
              it.className == "android.widget.TextView" &&
              it.contentChangeTypes and AccessibilityEvent.CONTENT_CHANGE_TYPE_TEXT != 0
          },
          2_000,
        )
      assertNotNull(event)
    }
  }

  @Test
  fun clickAndWaitForNewWindow() {
    launch<ViewsActivity>().use {
      val opened = device.findObject(By.res(PKG, "settings")).clickAndWait(Until.newWindow(), 2_000)
      assertTrue("no TYPE_WINDOW_STATE_CHANGED after the click", opened)
      assertTrue(device.hasObject(By.text("Settings")))
      assertTrue(device.hasObject(By.desc("Volume up")))
    }
  }

  @Test
  fun scrollReportsTheEnd() {
    launch<ListActivity>().use {
      val list = device.findObject(By.res(PKG, "list"))
      assertTrue("a first scroll down should leave more to scroll", list.scroll(Direction.DOWN, 1f))
      val row = list.scrollUntil(Direction.DOWN, Until.findObject(By.text("Row 39")))
      assertNotNull(row)
      assertFalse("a fling at the end should report no more content", list.fling(Direction.DOWN))
    }
  }
}
