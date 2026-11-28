package ee.schimke.composeai.simulator.shadows.gms;

import android.net.Uri;
import ee.schimke.composeai.simulator.gms.scanner.GmsScanner;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/** Shadow for {@code com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult$Pdf}. */
@Implements(
    className = "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult$Pdf",
    isInAndroidSdk = false)
public class ShadowGmsDocumentScanningPdf {

  public static final String GMS_DOCUMENT_SCANNING_PDF =
      "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult$Pdf";

  @RealObject private Object realPdf;

  @Implementation
  protected Uri getUri() {
    GmsScanner engine = GmsScanner.current();
    return engine != null && realPdf != null ? engine.pdfUri(realPdf) : null;
  }

  @Implementation
  protected int getPageCount() {
    GmsScanner engine = GmsScanner.current();
    return engine != null && realPdf != null ? engine.pdfPageCount(realPdf) : 0;
  }
}
