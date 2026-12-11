package ee.schimke.composeai.samples.debugtools

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import com.chuckerteam.chucker.api.Chucker
import java.io.IOException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/**
 * A URL field; Get and Post (through Chucker and the logging interceptor); Chucker, which opens
 * Chucker's transaction list; and Leak, which opens an activity that leaks itself for LeakCanary.
 */
class MainActivity : Activity() {
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val client = (application as DebugToolsApp).client
    val url = EditText(this).apply { setText(intent.getStringExtra(EXTRA_URL) ?: DEFAULT_URL) }
    val result = TextView(this)
    fun fetch(request: Request) {
      result.text = "…"
      client
        .newCall(request)
        .enqueue(
          object : Callback {
            override fun onFailure(call: Call, e: IOException) {
              runOnUiThread { result.text = "failed: $e" }
            }

            override fun onResponse(call: Call, response: Response) {
              val text = response.use { "${it.code} ${it.body.string()}" }
              runOnUiThread { result.text = text }
            }
          },
        )
    }
    val buttons =
      listOf(
        "Get" to { fetch(Request.Builder().url(url.text.toString()).build()) },
        "Post" to
          {
            val body = """{"from":"debug-tools"}""".toRequestBody("application/json".toMediaType())
            fetch(
              Request.Builder()
                .url(url.text.toString())
                .header("Authorization", "Bearer sample-secret")
                .post(body)
                .build(),
            )
          },
        "Chucker" to { startActivity(Chucker.getLaunchIntent(this)) },
        "Leak" to { startActivity(Intent(this, LeakyActivity::class.java)) },
      )
    setContentView(
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // Edge to edge (targetSdk 35+): below the action bar and status bar, not under them.
        fitsSystemWindows = true
        addView(url)
        for ((label, action) in buttons) addView(
          Button(this@MainActivity).apply {
            text = label
            setOnClickListener { action() }
          },
        )
        addView(result)
      },
    )
  }

  private companion object {
    const val EXTRA_URL = "url"
    const val DEFAULT_URL = "http://127.0.0.1:8765/hello"
  }
}
