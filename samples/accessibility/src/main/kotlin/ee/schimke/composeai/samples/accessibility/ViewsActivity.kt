package ee.schimke.composeai.samples.accessibility

import android.app.Activity
import android.graphics.Color
import android.os.Bundle
import android.widget.Button
import android.widget.CheckBox
import android.widget.EditText
import android.widget.ImageButton
import android.widget.TextView

/**
 * An order form in plain views. With [EXTRA_FAULTY] the screen keeps its layout but breaks three
 * things ATF checks: the remove button loses its label and shrinks below 48dp, and the status line
 * is drawn in a colour too close to its background.
 */
class ViewsActivity : Activity() {
  private var count = 0

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    setContentView(R.layout.views)
    val countView = findViewById<TextView>(R.id.count)
    val status = findViewById<TextView>(R.id.status)
    findViewById<ImageButton>(R.id.add).setOnClickListener {
      count++
      countView.text = "$count items"
    }
    findViewById<ImageButton>(R.id.remove).setOnClickListener {
      if (count > 0) count--
      countView.text = "$count items"
    }
    findViewById<Button>(R.id.submit).setOnClickListener {
      val name = findViewById<EditText>(R.id.name).text
      val gift = if (findViewById<CheckBox>(R.id.gift).isChecked) ", gift wrapped" else ""
      status.text = "Submitted $count for $name$gift"
    }
    findViewById<Button>(R.id.settings).setOnClickListener {
      startActivity(android.content.Intent(this, ComposeActivity::class.java))
    }
    if (intent.getBooleanExtra(EXTRA_FAULTY, false)) {
      val remove = findViewById<ImageButton>(R.id.remove)
      remove.contentDescription = null
      val size = (24 * resources.displayMetrics.density).toInt()
      remove.layoutParams =
        remove.layoutParams.apply {
          width = size
          height = size
        }
      status.setTextColor(Color.rgb(0xDD, 0xDD, 0xDD))
      status.text = "Not submitted"
    }
  }

  companion object {
    const val EXTRA_FAULTY = "faulty"
  }
}
