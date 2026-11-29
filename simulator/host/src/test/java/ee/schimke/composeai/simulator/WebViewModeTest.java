package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

/** {@code --webview}: which WebView the sandbox's shadow map gets. */
public class WebViewModeTest {

  private static final List<String> SHADOWS =
      List.of(
          "ee.schimke.composeai.simulator.shadows.SimulatorShadowWebView",
          "ee.schimke.composeai.simulator.shadows.SimulatorShadowCookieManager",
          "ee.schimke.composeai.simulator.shadows.SimulatorShadowWebSettings");

  @Test
  public void chromiumIsTheDefault() {
    assertTrue(WebViewMode.enabled(null));
    assertTrue(WebViewMode.enabled("chromium"));
    assertEquals(SHADOWS, SimulatorSandbox.webViewShadows(null));
    assertEquals(SHADOWS, SimulatorSandbox.webViewShadows("chromium"));
  }

  @Test
  public void noneKeepsRobolectricsWebView() {
    assertFalse(WebViewMode.enabled("none"));
    assertFalse(WebViewMode.enabled("robolectric"));
    assertEquals(List.of(), SimulatorSandbox.webViewShadows("none"));
    assertEquals("composeai.simulator.webview", WebViewMode.PROPERTY);
  }
}
