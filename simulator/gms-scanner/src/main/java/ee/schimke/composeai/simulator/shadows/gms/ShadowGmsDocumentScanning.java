package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.scanner.GmsScanner;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.mlkit.vision.documentscanner.GmsDocumentScanning} returning a
 * dynamic {@code GmsDocumentScanner} proxy backed by {@link GmsScanner}.
 */
@Implements(
    className = "com.google.mlkit.vision.documentscanner.GmsDocumentScanning",
    isInAndroidSdk = false)
public class ShadowGmsDocumentScanning {

  public static final String GMS_DOCUMENT_SCANNING =
      "com.google.mlkit.vision.documentscanner.GmsDocumentScanning";

  @Implementation
  protected static Object getClient(
      @org.robolectric.annotation.ClassName(
              "com.google.mlkit.vision.documentscanner.GmsDocumentScannerOptions")
          Object options) {
    GmsScanner engine = GmsScanner.current();
    if (engine == null) return null;
    ClassLoader loader =
        options != null
            ? options.getClass().getClassLoader()
            : ShadowGmsDocumentScanning.class.getClassLoader();
    return engine.createDocumentScanner(loader, options);
  }
}
