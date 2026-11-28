package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Intent;
import ee.schimke.composeai.simulator.gms.scanner.GmsScanner;
import java.util.List;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult}.
 */
@Implements(
    className = "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult",
    isInAndroidSdk = false)
public class ShadowGmsDocumentScanningResult {

  public static final String GMS_DOCUMENT_SCANNING_RESULT =
      "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult";

  @RealObject private Object realResult;

  @Implementation
  protected static Object fromActivityResultIntent(Intent intent) {
    GmsScanner engine = GmsScanner.current();
    if (engine == null) return null;
    ClassLoader loader = Intent.class.getClassLoader();
    if (loader == null) loader = Thread.currentThread().getContextClassLoader();
    if (loader == null) loader = ShadowGmsDocumentScanningResult.class.getClassLoader();
    return engine.fromActivityResultIntent(intent, loader);
  }

  @Implementation
  protected List<?> getPages() {
    GmsScanner engine = GmsScanner.current();
    if (engine == null || realResult == null) return null;
    return engine.pagesForResult(realResult, realResult.getClass().getClassLoader());
  }

  @Implementation
  protected Object getPdf() {
    GmsScanner engine = GmsScanner.current();
    if (engine == null || realResult == null) return null;
    return engine.pdfForResult(realResult, realResult.getClass().getClassLoader());
  }
}
