package ee.schimke.composeai.samples.accessibility

import android.view.View
import androidx.test.espresso.Espresso.onView
import androidx.test.espresso.accessibility.AccessibilityChecks
import androidx.test.espresso.action.ViewActions.click
import androidx.test.espresso.matcher.ViewMatchers.withId
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityCheckResult.AccessibilityCheckResultType
import com.google.android.apps.common.testing.accessibility.framework.AccessibilityViewCheckResult
import com.google.android.apps.common.testing.accessibility.framework.integrations.espresso.AccessibilityValidator
import com.google.android.apps.common.testing.accessibility.framework.integrations.espresso.AccessibilityViewCheckException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/** ATF on views: Espresso's per-action AccessibilityChecks, and the validator called directly. */
@RunWith(AndroidJUnit4::class)
class EspressoAtfTest {

  private fun check(faulty: Boolean): List<AccessibilityViewCheckResult> {
    var results: List<AccessibilityViewCheckResult> = emptyList()
    launch<ViewsActivity>(faulty).use { scenario ->
      scenario.onActivity { activity ->
        val root: View = activity.window.decorView
        results =
          AccessibilityValidator()
            .setRunChecksFromRootView(true)
            .setThrowExceptionFor(null)
            .checkAndReturnResults(root)
      }
    }
    return results.filter {
      it.type == AccessibilityCheckResultType.ERROR ||
        it.type == AccessibilityCheckResultType.WARNING
    }
  }

  private fun List<AccessibilityViewCheckResult>.summary() =
    joinToString("\n") {
      "${it.type} ${it.sourceCheckClass.simpleName} ${it.view}: ${it.getMessage(java.util.Locale.ENGLISH)}"
    }

  @Test
  fun wellFormedViewsPass() {
    val problems = check(faulty = false)
    assertTrue(problems.summary(), problems.isEmpty())
  }

  @Test
  fun faultyViewsReportLabelTouchTargetAndContrast() {
    val problems = check(faulty = true)
    val checks = problems.map { it.sourceCheckClass.simpleName }.toSet()
    println("ATF views:\n" + problems.summary())
    assertTrue(problems.summary(), "SpeakableTextPresentCheck" in checks)
    assertTrue(problems.summary(), "TouchTargetSizeCheck" in checks)
    assertTrue(problems.summary(), "TextContrastCheck" in checks)
  }

  @Test
  fun espressoAccessibilityChecksFailAnActionOnAFaultyScreen() {
    AccessibilityChecks.enable().setRunChecksFromRootView(true)
    launch<ViewsActivity>(faulty = false).use { onView(withId(R.id.add)).perform(click()) }
    launch<ViewsActivity>(faulty = true).use {
      val e =
        assertThrows(AccessibilityViewCheckException::class.java) {
          onView(withId(R.id.add)).perform(click())
        }
      assertTrue(e.message, e.results.isNotEmpty())
      assertEquals(
        true,
        e.results.any { it.sourceCheckClass.simpleName == "SpeakableTextPresentCheck" },
      )
    }
  }
}
