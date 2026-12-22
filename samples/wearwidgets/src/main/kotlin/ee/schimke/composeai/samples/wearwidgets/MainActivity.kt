package ee.schimke.composeai.samples.wearwidgets

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.Gravity
import android.widget.TextView
import androidx.glance.wear.GlanceWearWidgetManager
import kotlinx.coroutines.MainScope
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * The app behind the widgets. Started with an `update` extra it changes what [Counter] shows, and
 * has it updated: `one` with `triggerUpdate`, `all` with `triggerUpdateAll`, and `none` not at all.
 */
class MainActivity : Activity() {
  private val scope = MainScope()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(
      TextView(this).apply {
        text = "Widget fixtures"
        gravity = Gravity.CENTER
      },
    )
    update(intent)
  }

  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    update(intent)
  }

  override fun onDestroy() {
    scope.cancel()
    super.onDestroy()
  }

  private fun update(intent: Intent) {
    val how = intent.getStringExtra("update") ?: return
    Counter.count++
    val widget = Counter()
    scope.launch {
      when (how) {
        "one" ->
          GlanceWearWidgetManager(this@MainActivity)
            .fetchActiveWidgets(Counter::class)
            .firstOrNull()
            ?.let { widget.triggerUpdate(this@MainActivity, it.instanceId) }
        "all" -> widget.triggerUpdateAll(this@MainActivity)
      }
    }
  }
}
