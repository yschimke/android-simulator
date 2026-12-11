package ee.schimke.composeai.samples.debugtools

import android.app.Activity
import android.os.Bundle
import android.widget.TextView

/**
 * Stores itself in a static field and finishes, so LeakCanary sees a destroyed activity retained.
 */
class LeakyActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(TextView(this).apply { text = "Leaking…" })
    leaked += this
    finish()
  }

  companion object {
    @JvmStatic val leaked = mutableListOf<Activity>()
  }
}
