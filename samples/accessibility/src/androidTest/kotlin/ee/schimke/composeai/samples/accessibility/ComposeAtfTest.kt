package ee.schimke.composeai.samples.accessibility

import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.junit4.accessibility.enableAccessibilityChecks
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.tryPerformAccessibilityChecks
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.apps.common.testing.accessibility.framework.integrations.espresso.AccessibilityViewCheckException
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** ATF on Compose through the test rule's enableAccessibilityChecks. */
@OptIn(ExperimentalTestApi::class)
@RunWith(AndroidJUnit4::class)
class ComposeAtfTest {
  @get:Rule val rule = createEmptyComposeRule()

  @Test
  fun wellFormedComposePasses() {
    launch<ComposeActivity>(faulty = false).use {
      rule.enableAccessibilityChecks()
      rule.onRoot().tryPerformAccessibilityChecks()
      rule.onNodeWithTag("wifi").performClick()
    }
  }

  @Test
  fun faultyComposeFails() {
    launch<ComposeActivity>(faulty = true).use {
      rule.enableAccessibilityChecks()
      val e =
        assertThrows(AccessibilityViewCheckException::class.java) {
          rule.onRoot().tryPerformAccessibilityChecks()
        }
      val checks = e.results.map { it.sourceCheckClass.simpleName }.toSet()
      println(
        "ATF compose: " +
          e.results.joinToString("\n") {
            "${it.sourceCheckClass.simpleName}: ${it.getMessage(java.util.Locale.ENGLISH)}"
          },
      )
      // The 20dp box is not a TouchTargetSizeCheck failure: Compose widens a clickable's touch
      // bounds, and the bounds it reports, to the 48dp minimum.
      assertTrue(checks.toString(), "SpeakableTextPresentCheck" in checks)
    }
  }
}
