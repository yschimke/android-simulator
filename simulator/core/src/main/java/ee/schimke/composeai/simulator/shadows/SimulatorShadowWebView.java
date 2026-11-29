package ee.schimke.composeai.simulator.shadows;

import android.content.pm.PackageInfo;
import android.webkit.WebView;
import ee.schimke.composeai.simulator.WebViews;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadows.ShadowViewGroup;
import org.robolectric.util.ReflectionHelpers;

/**
 * A {@link WebView} that loads and draws its pages. Robolectric's shadow records the calls and does
 * nothing else; this one replaces it, so the framework's own {@code WebView} runs and hands every
 * call to its provider, which is the simulator's ({@link WebViews#provider}): a page of the host
 * Chromium. Only the provider's creation and the WebView package are shadowed. Added to the shadow
 * map by {@code SimulatorSandbox} unless {@code -Dcomposeai.simulator.webview=robolectric}.
 */
@Implements(WebView.class)
public class SimulatorShadowWebView extends ShadowViewGroup {

  @RealObject private WebView realWebView;

  @Implementation
  protected void ensureProviderCreated() {
    if (ReflectionHelpers.getField(realWebView, "mProvider") == null) {
      ReflectionHelpers.setField(realWebView, "mProvider", WebViews.provider(realWebView));
    }
  }

  @Implementation
  protected static PackageInfo getCurrentWebViewPackage() {
    return WebViews.currentPackage();
  }
}
