package ee.schimke.composeai.simulator.shadows.gms;

import android.net.Uri;
import ee.schimke.composeai.simulator.gms.scanner.GmsScanner;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/** Shadow for {@code com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult$Page}. */
@Implements(
    className = "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult$Page",
    isInAndroidSdk = false)
public class ShadowGmsDocumentScanningPage {

  public static final String GMS_DOCUMENT_SCANNING_PAGE =
      "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult$Page";

  @RealObject private Object realPage;

  @Implementation
  protected Uri getImageUri() {
    GmsScanner engine = GmsScanner.current();
    return engine != null && realPage != null ? engine.pageImageUri(realPage) : null;
  }
}
