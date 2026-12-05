package ee.schimke.composeai.simulator;

import org.robolectric.fakes.RoboWebSettings;

/**
 * A WebView's settings: Robolectric's record of every value, with the ones the page feels sent to
 * it. {@code userAgentString} (a device WebView's own by default, {@link WebViews#defaultUserAgent},
 * with {@code ; wv}), {@code javaScriptEnabled} (off by default, as on a device: {@code
 * Emulation.setScriptExecutionDisabled}), {@code textZoom} ({@code -webkit-text-size-adjust}) and
 * {@code blockNetworkLoads} (the page offline, {@code Network.emulateNetworkConditions}) and {@code
 * useWideViewPort} (the page's viewport tag, else the view's width, {@link WebViewTab#wideViewPort}).
 * The rest
 * are recorded only: DOM storage, for one, is always on.
 */
final class SimulatorWebSettings extends RoboWebSettings {

  private final WebViewProviderHandler page;
  private String userAgent;
  private boolean algorithmicDarkening;

  SimulatorWebSettings(WebViewProviderHandler page) {
    this.page = page;
  }

  /** Recorded only (API 33+; androidx.webkit's {@code WebSettingsCompat} sets it). */
  @Override
  public synchronized void setAlgorithmicDarkeningAllowed(boolean allow) {
    algorithmicDarkening = allow;
  }

  @Override
  public synchronized boolean isAlgorithmicDarkeningAllowed() {
    return algorithmicDarkening;
  }

  @Override
  public synchronized String getUserAgentString() {
    return userAgent != null ? userAgent : WebViews.defaultUserAgent();
  }

  @Override
  public synchronized void setUserAgentString(String ua) {
    userAgent = ua == null || ua.isEmpty() ? null : ua;
    super.setUserAgentString(ua);
    page.userAgent(getUserAgentString());
  }

  @Override
  public synchronized void setJavaScriptEnabled(boolean enabled) {
    super.setJavaScriptEnabled(enabled);
    page.scriptsEnabled(enabled);
  }

  @Override
  public synchronized void setBlockNetworkLoads(boolean block) {
    boolean changed = block != getBlockNetworkLoads();
    super.setBlockNetworkLoads(block);
    if (changed) page.networkBlocked(block);
  }

  @Override
  public synchronized void setUseWideViewPort(boolean use) {
    boolean changed = use != getUseWideViewPort();
    super.setUseWideViewPort(use);
    if (changed) page.wideViewPort(use);
  }

  @Override
  public void setTextZoom(int textZoom) {
    boolean changed = textZoom != getTextZoom();
    super.setTextZoom(textZoom);
    if (changed) page.textZoom(textZoom);
  }
}
