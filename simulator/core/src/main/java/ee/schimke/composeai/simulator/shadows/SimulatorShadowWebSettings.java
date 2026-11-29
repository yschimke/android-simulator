package ee.schimke.composeai.simulator.shadows;

import android.content.Context;
import android.webkit.WebSettings;
import ee.schimke.composeai.simulator.WebViews;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/** {@code WebSettings.getDefaultUserAgent}: a device WebView's, of the engine's Chrome version. */
@Implements(WebSettings.class)
public class SimulatorShadowWebSettings {

  @Implementation
  protected static String getDefaultUserAgent(Context context) {
    return WebViews.defaultUserAgent();
  }
}
