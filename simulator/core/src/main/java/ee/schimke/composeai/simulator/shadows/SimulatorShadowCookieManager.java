package ee.schimke.composeai.simulator.shadows;

import android.webkit.CookieManager;
import ee.schimke.composeai.simulator.WebViews;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * {@code CookieManager.getInstance()}: the cookies of the app's WebViews, in the Chromium context
 * they share ({@link WebViews#cookieManager}), in place of Robolectric's store that no page reads.
 */
@Implements(CookieManager.class)
public class SimulatorShadowCookieManager {

  @Implementation
  protected static CookieManager getInstance() {
    return WebViews.cookieManager();
  }
}
