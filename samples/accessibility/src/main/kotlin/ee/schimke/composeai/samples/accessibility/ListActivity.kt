package ee.schimke.composeai.samples.accessibility

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Forty rows in a ScrollView: what UiAutomator's scroll, fling and scrollUntil drive. */
class ListActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val rows = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
    val height = (64 * resources.displayMetrics.density).toInt()
    for (i in 0 until 40) {
      rows.addView(
        TextView(this).apply {
          text = "Row $i"
          textSize = 20f
          setTextColor(Color.BLACK)
        },
        LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, height),
      )
    }
    setContentView(
      ScrollView(this).apply {
        id = R.id.list
        setBackgroundColor(Color.WHITE)
        addView(rows)
      },
    )
  }
}
