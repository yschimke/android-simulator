package android.webkit;

/**
 * A {@link WebResourceError} of the simulator's WebView ({@code
 * ee.schimke.composeai.simulator.WebViewProviderHandler}). Its constructor is public on a device
 * but not in {@code android.jar}'s stubs, hence this package.
 */
public final class SimulatorWebResourceError extends WebResourceError {

  private final int code;
  private final CharSequence description;

  public SimulatorWebResourceError(int code, CharSequence description) {
    this.code = code;
    this.description = description;
  }

  @Override
  public int getErrorCode() {
    return code;
  }

  @Override
  public CharSequence getDescription() {
    return description;
  }
}
