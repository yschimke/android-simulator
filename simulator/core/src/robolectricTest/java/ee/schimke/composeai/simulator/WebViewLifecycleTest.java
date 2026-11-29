package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;
import static org.junit.Assume.assumeTrue;
import static org.robolectric.Shadows.shadowOf;

import android.app.Activity;
import android.os.Looper;
import android.webkit.WebView;
import android.widget.FrameLayout;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowCookieManager;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowWebSettings;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowWebView;
import java.io.File;
import java.util.function.BooleanSupplier;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.BeforeClass;
import org.junit.Test;
import org.junit.runner.RunWith;
import org.robolectric.Robolectric;
import org.robolectric.RobolectricTestRunner;
import org.robolectric.annotation.Config;
import org.robolectric.annotation.GraphicsMode;

/**
 * A WebView's page over the view's life: painted only while the view is on screen, closed by
 * {@code destroy()}, and closed too when the app lets go of the view without it (as Home Assistant
 * Companion's onboarding does), so it costs no Chromium renderer after. Skipped without Chromium.
 */
@RunWith(RobolectricTestRunner.class)
@Config(
    sdk = 35,
    shadows = {
      SimulatorShadowWebView.class,
      SimulatorShadowCookieManager.class,
      SimulatorShadowWebSettings.class
    })
@GraphicsMode(GraphicsMode.Mode.NATIVE)
public class WebViewLifecycleTest {

  @BeforeClass
  public static void needsChromium() {
    boolean found = false;
    for (String path :
        new String[] {
          System.getenv("COMPOSE_PREVIEW_CHROMIUM"),
          System.getenv("CHROME_PATH"),
          "/opt/pw-browsers/chromium",
          "/usr/bin/chromium",
          "/usr/bin/google-chrome"
        }) {
      if (path != null && new File(path).canExecute()) found = true;
    }
    assumeTrue("no Chromium installed", found);
  }

  private static void await(String what, BooleanSupplier done) {
    long deadline = System.currentTimeMillis() + 20_000;
    while (!done.getAsBoolean()) {
      if (System.currentTimeMillis() > deadline) throw new AssertionError("timed out: " + what);
      try {
        Thread.sleep(50);
      } catch (InterruptedException e) {
        throw new AssertionError(e);
      }
      shadowOf(Looper.getMainLooper()).idle();
    }
  }

  private static JSONArray pages() {
    try {
      return WebViews.command(new JSONObject()).getJSONArray("tabs");
    } catch (Exception e) {
      throw new AssertionError(e);
    }
  }

  private static JSONObject page(int id) {
    JSONArray pages = pages();
    for (int i = 0; i < pages.length(); i++) {
      if (pages.optJSONObject(i).optInt("tab") == id) return pages.optJSONObject(i);
    }
    return null;
  }

  private static int newest() {
    JSONArray pages = pages();
    return pages.optJSONObject(pages.length() - 1).optInt("tab");
  }

  @Test
  public void onlyAViewOnScreenIsPainted() {
    Activity activity = Robolectric.setupActivity(Activity.class);
    FrameLayout content = new FrameLayout(activity);
    activity.setContentView(content);
    WebView webView = new WebView(activity);
    int id = newest();
    content.addView(webView, new FrameLayout.LayoutParams(-1, -1));
    shadowOf(Looper.getMainLooper()).idle();
    assertTrue(page(id).optBoolean("shown"));
    content.removeView(webView);
    shadowOf(Looper.getMainLooper()).idle();
    assertFalse(page(id).optBoolean("attached"));
    assertFalse(page(id).optBoolean("shown"));
    webView.destroy();
    assertEquals(null, page(id));
  }

  @Test
  public void aWebViewTheAppDropsClosesItsPage() {
    Activity activity = Robolectric.setupActivity(Activity.class);
    int id = drop(activity);
    await(
        "the dropped WebView's page to close",
        () -> {
          System.gc();
          return page(id) == null;
        });
  }

  /** A WebView made, loaded and let go of; its id. */
  private static int drop(Activity activity) {
    WebView webView = new WebView(activity);
    webView.loadUrl("about:blank");
    shadowOf(Looper.getMainLooper()).idle();
    return newest();
  }
}
