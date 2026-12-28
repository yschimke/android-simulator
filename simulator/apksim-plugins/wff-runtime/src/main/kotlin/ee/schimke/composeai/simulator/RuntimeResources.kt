package ee.schimke.composeai.simulator

import android.content.res.Resources
import androidx.wear.watchface.complications.data.R

/**
 * The running app's resources, and the texts of androidx's complications, whose own resources do
 * not come with a JAR.
 */
@Suppress("DEPRECATION") // The constructor.
internal class RuntimeResources(app: Resources) :
  Resources(app.assets, app.displayMetrics, app.configuration) {
  override fun getText(id: Int): CharSequence = TEXTS[id] ?: super.getText(id)

  private companion object {
    val TEXTS =
      mapOf(
        R.string.a11y_no_data to "No data",
        R.string.a11y_no_permission to "No permission to access data",
        R.string.a11y_template_range to "%1\$f of %2\$f",
        R.string.time_difference_now to "Now",
        R.string.time_difference_short_days_and_hours to "%1\$s %2\$s",
        R.string.time_difference_short_hours_and_minutes to "%1\$s %2\$s",
      )
  }
}
