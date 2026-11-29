package ee.schimke.composeai.samples.accessibility

import android.app.Activity
import android.content.Intent
import androidx.test.core.app.ActivityScenario
import androidx.test.core.app.ApplicationProvider

const val PKG = "ee.schimke.composeai.samples.accessibility"

inline fun <reified A : Activity> launch(faulty: Boolean = false): ActivityScenario<A> =
  ActivityScenario.launch(
    Intent(ApplicationProvider.getApplicationContext(), A::class.java)
      .putExtra(ViewsActivity.EXTRA_FAULTY, faulty),
  )
