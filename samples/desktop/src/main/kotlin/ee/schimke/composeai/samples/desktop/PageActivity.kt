package ee.schimke.composeai.samples.desktop

import android.annotation.SuppressLint
import android.app.Activity
import android.os.Bundle
import android.util.Base64
import android.webkit.JavascriptInterface
import android.webkit.WebView

/**
 * A page of the app's own in a `WebView`: its text, a script that calls the app, a button and an
 * H.264 clip. Started by name (`.github/scripts/webview_check.py`), as nothing in the app opens it.
 */
class PageActivity : Activity() {
  @SuppressLint("SetJavaScriptEnabled")
  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    val web = WebView(this)
    web.settings.javaScriptEnabled = true
    web.addJavascriptInterface(App(), "App")
    setContentView(web)
    web.loadUrl("file:///android_asset/page/index.html")
  }

  private inner class App {
    @JavascriptInterface fun answer(word: String): String = word.uppercase()

    @JavascriptInterface
    fun clip(): String =
      assets.open("page/red.mp4").use { Base64.encodeToString(it.readBytes(), Base64.NO_WRAP) }
  }
}
