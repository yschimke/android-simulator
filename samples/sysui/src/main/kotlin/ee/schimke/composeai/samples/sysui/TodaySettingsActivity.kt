package ee.schimke.composeai.samples.sysui

import android.app.Activity
import android.appwidget.AppWidgetManager
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.Switch

/** One Today widget's settings: whether it leads with how many tasks are left. */
class TodaySettingsActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val id =
      intent.getIntExtra(
        AppWidgetManager.EXTRA_APPWIDGET_ID,
        AppWidgetManager.INVALID_APPWIDGET_ID,
      )
    val result = Intent().putExtra(AppWidgetManager.EXTRA_APPWIDGET_ID, id)
    setResult(RESULT_CANCELED, result)
    setContentView(R.layout.today_settings)
    val showCount = findViewById<Switch>(R.id.show_count)
    showCount.isChecked = TodayWidget.showsCount(this, id)
    findViewById<Button>(R.id.save).setOnClickListener {
      TodayWidget.setShowsCount(this, id, showCount.isChecked)
      TodayWidget.update(this, AppWidgetManager.getInstance(this), id)
      setResult(RESULT_OK, result)
      finish()
    }
  }
}
