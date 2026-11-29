package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import android.app.Activity;
import android.webkit.WebView;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;

/**
 * {@code --webview none}: the sandbox has none of the simulator's WebView shadows, so a WebView is
 * Robolectric's, which records its loads, and nothing starts a Chromium. (A launch's own SDK, so
 * this sandbox's statics are its own.)
 */
@RunWith(RobolectricTestRunner.class)
@Config(sdk = 34)
public class InertWebViewTest {

  @Test
  public void robolectricsWebViewStartsNoChromium() {
    Activity activity = Robolectric.setupActivity(Activity.class);
    WebView webView = new WebView(activity);
    webView.getSettings().setJavaScriptEnabled(true);
    webView.loadUrl("http://10.0.2.2:1/");
    webView.evaluateJavascript("1 + 1", null);
    assertEquals("http://10.0.2.2:1/", webView.getUrl());
    assertNull(WebViews.startedChromium());
  }
}
