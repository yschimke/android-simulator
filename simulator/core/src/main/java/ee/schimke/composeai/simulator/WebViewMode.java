package ee.schimke.composeai.simulator;

/**
 * {@code --webview}: {@code chromium} (the default) draws the app's WebView with a host Chromium
 * ({@link WebViews}); {@code none} keeps Robolectric's WebView, which loads and draws nothing and
 * starts no Chromium. {@code robolectric} is {@code none}. Independent of {@code --browser}.
 * Android-free, for the sandbox to read before Android's classes load.
 */
public final class WebViewMode {

  /** The system property {@code --webview} sets. */
  public static final String PROPERTY = "composeai.simulator.webview";

  public static final String CHROMIUM = "chromium";

  public static final String NONE = "none";

  private WebViewMode() {}

  /** Whether this run's WebView is Chromium's. */
  public static boolean enabled() {
    return enabled(System.getProperty(PROPERTY));
  }

  /** Whether {@code --webview [mode]} is Chromium's WebView: unset and {@code chromium} are. */
  public static boolean enabled(String mode) {
    return mode == null || !(NONE.equals(mode) || "robolectric".equals(mode));
  }
}
