package ee.schimke.composeai.samples.wearwidgets

import android.app.Activity
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView

/** The app behind the widgets: what a widget host needs installed, and nothing else. */
class MainActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(
      TextView(this).apply {
        text = "Widget fixtures"
        gravity = Gravity.CENTER
      },
    )
  }
}
