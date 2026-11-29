package ee.schimke.composeai.samples.accessibility

import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * The tree an accessibility service sees, read through UiAutomation as UiAutomator reads it: roles,
 * labels, state, headings, ids, and actions performed on nodes rather than injected touches.
 */
@RunWith(AndroidJUnit4::class)
class NodeTreeTest {
  private val ui = InstrumentationRegistry.getInstrumentation().uiAutomation

  private fun root(): AccessibilityNodeInfo {
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    return assertNotNull(ui.rootInActiveWindow).let { ui.rootInActiveWindow!! }
  }

  private fun byId(id: String) = root().findAccessibilityNodeInfosByViewId("$PKG:id/$id").single()

  /** A Compose test tag, exposed by testTagsAsResourceId as the bare tag. */
  private fun byTag(tag: String) = all(root()).single { it.viewIdResourceName == tag }

  private fun all(
    node: AccessibilityNodeInfo,
    out: MutableList<AccessibilityNodeInfo> = mutableListOf(),
  ): List<AccessibilityNodeInfo> {
    out += node
    for (i in 0 until node.childCount) node.getChild(i)?.let { all(it, out) }
    return out
  }

  @Test
  fun viewsTreeHasRolesLabelsAndState() {
    launch<ViewsActivity>().use {
      val nodes = all(root())
      assertEquals("android.widget.Button", byId("submit").className)
      assertEquals("Add item", byId("add").contentDescription)
      assertTrue(byId("title").isHeading)
      assertEquals("Name", byId("name").hintText)
      assertTrue(byId("name").isEditable)
      assertTrue(byId("gift").isCheckable)
      assertEquals(android.view.View.ACCESSIBILITY_LIVE_REGION_POLITE, byId("count").liveRegion)
      assertTrue(nodes.any { it.text?.toString() == "Gift wrap" })
      assertTrue(root().findAccessibilityNodeInfosByText("Submit").isNotEmpty())
    }
  }

  @Test
  fun nodeActionsReachTheViews() {
    launch<ViewsActivity>().use {
      assertTrue(byId("add").performAction(AccessibilityNodeInfo.ACTION_CLICK))
      assertTrue(byId("add").performAction(AccessibilityNodeInfo.ACTION_CLICK))
      assertEquals("2 items", byId("count").text.toString())
      assertTrue(byId("gift").performAction(AccessibilityNodeInfo.ACTION_CLICK))
      assertTrue(byId("gift").isChecked)
      val args =
        android.os.Bundle().apply {
          putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, "Ada")
        }
      assertTrue(byId("name").performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, args))
      assertTrue(byId("submit").performAction(AccessibilityNodeInfo.ACTION_CLICK))
      assertEquals("Submitted 2 for Ada, gift wrapped", byId("status").text.toString())
    }
  }

  /**
   * On a device, connecting UiAutomation enables accessibility for every app, which Compose reads
   * before it builds its semantics into nodes. Accessibility focus needs touch exploration
   * (TalkBack) on top, which a UiAutomator test does not turn on.
   */
  @Test
  fun accessibilityIsEnabledWhileUiAutomationIsConnected() {
    launch<ViewsActivity>().use {
      val manager =
        ApplicationProvider.getApplicationContext<android.content.Context>()
          .getSystemService(android.view.accessibility.AccessibilityManager::class.java)
      println(
        "a11y enabled=${manager.isEnabled} touchExploration=${manager.isTouchExplorationEnabled}",
      )
      assertTrue(manager.isEnabled)
    }
  }

  @Test
  fun composeSemanticsBecomeNodes() {
    launch<ComposeActivity>().use {
      val nodes = all(root())
      val wifi = byTag("wifi")
      assertTrue(wifi.isCheckable)
      assertTrue(!wifi.isChecked)
      assertEquals(
        "Volume up",
        nodes.single { it.contentDescription?.toString() == "Volume up" }.contentDescription,
      )
      assertTrue(nodes.single { it.text?.toString() == "Settings" }.isHeading)
      assertEquals("5 of 10", byTag("volume").stateDescription?.toString())

      assertTrue(wifi.performAction(AccessibilityNodeInfo.ACTION_CLICK))
      assertTrue(byTag("wifi").isChecked)
      val up = nodes.single { it.contentDescription?.toString() == "Volume up" }
      val upButton = if (up.isClickable) up else up.parent
      assertTrue(upButton.performAction(AccessibilityNodeInfo.ACTION_CLICK))
      assertEquals("6 of 10", byTag("volume").stateDescription?.toString())
    }
  }
}
