package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.scanner.GmsScanner;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.mlkit.vision.codescanner.GmsBarcodeScanning} returning a dynamic
 * {@code GmsBarcodeScanner} proxy backed by {@link GmsScanner}.
 */
@Implements(
    className = "com.google.mlkit.vision.codescanner.GmsBarcodeScanning",
    isInAndroidSdk = false)
public class ShadowGmsBarcodeScanning {

  public static final String GMS_BARCODE_SCANNING =
      "com.google.mlkit.vision.codescanner.GmsBarcodeScanning";

  @Implementation
  protected static Object getClient(Context context) {
    return createScanner(context, null);
  }

  @Implementation
  protected static Object getClient(
      Context context,
      @org.robolectric.annotation.ClassName(
              "com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions")
          Object options) {
    return createScanner(context, options);
  }

  private static Object createScanner(Context context, Object options) {
    GmsScanner engine = GmsScanner.current();
    if (engine == null) return null;
    ClassLoader loader =
        options != null
            ? options.getClass().getClassLoader()
            : context != null
                ? context.getClassLoader()
                : ShadowGmsBarcodeScanning.class.getClassLoader();
    return engine.createBarcodeScanner(loader, options);
  }
}
