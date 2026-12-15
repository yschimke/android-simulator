package ee.schimke.composeai.samples.datalayer.watch

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.wearable.DataEvent
import com.google.android.gms.wearable.DataMapItem
import com.google.android.gms.wearable.Wearable

/**
 * Shows each Data Layer message it hears and the phone's `/count` data item as it changes, and
 * counts its own taps.
 */
class MainActivity : Activity() {
  private var taps = 0

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val status =
      TextView(this).apply {
        text = "Watch: waiting"
        textSize = 20f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
      }
    val data =
      TextView(this).apply {
        text = "Data: none"
        textSize = 16f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
      }
    val button =
      Button(this).apply {
        text = "Tap me"
        setOnClickListener {
          taps++
          status.text = "Watch: $taps taps"
        }
      }
    Wearable.getDataClient(this).addListener { events ->
      for (event in events) {
        if (event.type != DataEvent.TYPE_CHANGED || event.dataItem.uri.path != "/count") continue
        val count = DataMapItem.fromDataItem(event.dataItem).dataMap.getInt("count")
        runOnUiThread { data.text = "Data: count $count" }
      }
    }
    Wearable.getMessageClient(this).addListener { event ->
      runOnUiThread { status.text = "Watch got ${String(event.data)}" }
    }
    setContentView(
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(Color.rgb(120, 40, 40))
        addView(status)
        addView(data)
        addView(button)
      },
    )
  }
}
