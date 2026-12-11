package ee.schimke.composeai.samples.network

import android.app.Activity
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import java.io.IOException
import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response

/** A URL field, Get and Post buttons, and the response's status and body below them. */
class MainActivity : Activity() {
  private val client = OkHttpClient()

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val url = EditText(this).apply { setText(intent.getStringExtra(EXTRA_URL) ?: DEFAULT_URL) }
    val result = TextView(this).apply { id = R_RESULT }
    val get = Button(this).apply { text = "Get" }
    val post = Button(this).apply { text = "Post" }
    get.setOnClickListener { fetch(Request.Builder().url(url.text.toString()).build(), result) }
    post.setOnClickListener {
      val body = """{"from":"sample"}""".toRequestBody("application/json".toMediaType())
      fetch(Request.Builder().url(url.text.toString()).post(body).build(), result)
    }
    setContentView(
      LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        // Edge to edge (targetSdk 35+): below the action bar and status bar, not under them.
        fitsSystemWindows = true
        addView(url)
        addView(get)
        addView(post)
        addView(result)
      },
    )
  }

  private fun fetch(request: Request, result: TextView) {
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

  private companion object {
    const val EXTRA_URL = "url"
    const val DEFAULT_URL = "http://127.0.0.1:8765/hello"
    const val R_RESULT = 0x7f0a0001
  }
}
