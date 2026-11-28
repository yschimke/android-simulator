package ee.schimke.composeai.samples.accessibility

import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckPreset
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityHierarchyCheckResult
import com.google.android.apps.common.testing.accessibility.framework.Parameters
import com.google.android.apps.common.testing.accessibility.framework.uielement.AccessibilityHierarchyAndroid
import com.google.android.apps.common.testing.accessibility.framework.utils.contrast.BitmapImage
import java.util.Locale
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * ATF as Accessibility Scanner runs it: from the AccessibilityNodeInfo tree UiAutomation hands out
 * (any window, no view references) and a screenshot for contrast. This is what a black-box check of
 * a screen the test did not create (a launcher, another app) would use.
 */
@RunWith(AndroidJUnit4::class)
class NodeInfoAtfTest {
  private val ui = InstrumentationRegistry.getInstrumentation().uiAutomation

  private fun scan(): List<AccessibilityHierarchyCheckResult> {
    InstrumentationRegistry.getInstrumentation().waitForIdleSync()
    val root = ui.rootInActiveWindow!!
    val hierarchy =
      AccessibilityHierarchyAndroid.newBuilder(root, ApplicationProvider.getApplicationContext())
        .build()
    val parameters = Parameters().apply { putScreenCapture(BitmapImage(ui.takeScreenshot())) }
    return AccessibilityCheckPreset.getAccessibilityHierarchyChecksForPreset(
        AccessibilityCheckPreset.LATEST,
      )
      .flatMap { it.runCheckOnHierarchy(hierarchy, null, parameters) }
      .filter {
        it.type == AccessibilityCheckResultType.ERROR ||
          it.type == AccessibilityCheckResultType.WARNING
      }
  }

  private fun List<AccessibilityHierarchyCheckResult>.summary() =
    joinToString("\n") {
      "${it.type} ${it.sourceCheckClass.simpleName} ${it.element?.className}: ${it.getMessage(Locale.ENGLISH)}"
    }

  @Test
  fun wellFormedViewsPass() {
    launch<ViewsActivity>().use {
      val results = scan()
      println("ATF nodes (views ok):\n" + results.summary())
      assertTrue(results.summary(), results.isEmpty())
    }
  }

  @Test
  fun faultyViewsFail() {
    launch<ViewsActivity>(faulty = true).use {
      val results = scan()
      println("ATF nodes (views faulty):\n" + results.summary())
      val checks = results.map { it.sourceCheckClass.simpleName }.toSet()
      assertTrue(results.summary(), "SpeakableTextPresentCheck" in checks)
      assertTrue(results.summary(), "TouchTargetSizeCheck" in checks)
      assertTrue(results.summary(), "TextContrastCheck" in checks)
    }
  }

  @Test
  fun wellFormedComposePasses() {
    launch<ComposeActivity>().use {
      val results = scan()
      println("ATF nodes (compose ok):\n" + results.summary())
      assertTrue(results.summary(), results.isEmpty())
    }
  }

  @Test
  fun faultyComposeFails() {
    launch<ComposeActivity>(faulty = true).use {
      val results = scan()
      println("ATF nodes (compose faulty):\n" + results.summary())
      val checks = results.map { it.sourceCheckClass.simpleName }.toSet()
      assertTrue(results.summary(), "SpeakableTextPresentCheck" in checks)
      assertTrue(results.summary(), "TextContrastCheck" in checks)
    }
  }
}
