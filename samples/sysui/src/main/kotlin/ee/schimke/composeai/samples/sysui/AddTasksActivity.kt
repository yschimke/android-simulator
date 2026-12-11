package ee.schimke.composeai.samples.sysui

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.TextView

/** Shared text, one task a line: the app's own target in the share sheet. */
class AddTasksActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val shared = intent.getStringExtra(Intent.EXTRA_TEXT).orEmpty()
    setContentView(
      TextView(this).apply {
        text = "Add these tasks?\n\n$shared"
        textSize = 18f
        setPadding(48, 160, 48, 48)
      },
    )
  }
}
