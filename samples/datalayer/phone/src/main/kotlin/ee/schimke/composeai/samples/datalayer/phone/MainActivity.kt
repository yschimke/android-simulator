package ee.schimke.composeai.samples.datalayer.phone

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.view.Gravity
import android.widget.Button
import android.widget.LinearLayout
import android.widget.TextView
import com.google.android.gms.wearable.PutDataMapRequest
import com.google.android.gms.wearable.Wearable

/**
 * Counts its taps, and sends "hi <n>" to every connected node on each. The count shows at once;
 * "sent to <nodes>" once the node list answers, which without a paired watch it never does. Each
 * tap also puts the count as the data item `/count`, which the Data Layer syncs to the watch.
 */
class MainActivity : Activity() {
  private var taps = 0
  private var sent = 0

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val status =
      TextView(this).apply {
        text = "Phone: 0 sent"
        textSize = 22f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
      }
    val button =
      Button(this).apply {
        text = "Tap me"
        setOnClickListener {
          taps++
          status.text = "Phone: $taps taps"
          Wearable.getDataClient(this@MainActivity)
            .putDataItem(
              PutDataMapRequest.create("/count")
                .apply { dataMap.putInt("count", taps) }
                .asPutDataRequest()
                .setUrgent(),
            )
          Wearable.getNodeClient(this@MainActivity).connectedNodes.addOnSuccessListener { nodes ->
            for (node in nodes) {
              Wearable.getMessageClient(this@MainActivity)
                .sendMessage(node.id, "/hello", "hi ${sent + 1}".toByteArray())
            }
            sent++
            status.text = "Phone: $sent sent to ${nodes.size}"
          }
        }
      }
    setContentView(
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        gravity = Gravity.CENTER
        setBackgroundColor(Color.rgb(20, 90, 60))
        addView(status)
        addView(button)
      },
    )
  }
}
