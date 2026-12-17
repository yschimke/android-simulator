package ee.schimke.composeai.simulator.gms.scanner;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.IntentSender;
import com.google.android.gms.tasks.Task;
import com.google.mlkit.common.MlKitException;
import com.google.mlkit.vision.barcode.common.Barcode;
import com.google.mlkit.vision.codescanner.GmsBarcodeScanner;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanner;
import com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult;
import ee.schimke.composeai.simulator.PlayServices;
import java.util.ArrayDeque;
import java.util.List;
import java.util.Queue;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GmsScannerTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private GmsScanner scanner;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    scanner = GmsScanner.installForTest(queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    GmsScanner.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  @Test
  public void barcodeScannerReturnsQueuedAndDefaultBarcodes() throws Exception {
    GmsBarcodeScanner client = (GmsBarcodeScanner) scanner.createBarcodeScanner(loader, null);
    assertNotNull(client);
    assertTrue(PlayServices.isSimulatedApi(client));

    scanner.command(
        new JSONObject()
            .put("action", "scanBarcode")
            .put("value", "0123456789012")
            .put("format", "EAN_13")
            .put("valueType", "PRODUCT"));

    Task<Barcode> first = client.startScan();
    assertFalse(first.isComplete());
    drain();
    assertTrue(first.isSuccessful());
    assertEquals("0123456789012", first.getResult().getRawValue());
    assertEquals(GmsScanner.FORMAT_EAN_13, first.getResult().getFormat());
    assertEquals(GmsScanner.TYPE_PRODUCT, first.getResult().getValueType());

    // Next scan falls back to default QR URL.
    Task<Barcode> second = client.startScan();
    drain();
    assertTrue(second.isSuccessful());
    assertEquals("https://example.com/sim-qr", second.getResult().getRawValue());
    assertEquals(GmsScanner.FORMAT_QR_CODE, second.getResult().getFormat());
    assertEquals(GmsScanner.TYPE_URL, second.getResult().getValueType());
    assertEquals(2, scanner.scanCount());
  }

  @Test
  public void barcodeScannerHandlesCancelErrorAndMissingGms() throws Exception {
    GmsBarcodeScanner client = (GmsBarcodeScanner) scanner.createBarcodeScanner(loader, null);

    scanner.command(new JSONObject().put("barcodeOutcome", "canceled"));
    Task<Barcode> canceled = client.startScan();
    assertTrue(canceled.isCanceled());

    scanner.command(new JSONObject().put("barcodeOutcome", "error"));
    Task<Barcode> back = client.startScan();
    drain();
    assertEquals(
        GmsScannerTasks.MLKIT_INTERNAL, ((MlKitException) back.getException()).getErrorCode());
    assertEquals("Failed to scan code.", back.getException().getMessage());

    scanner.command(
        new JSONObject().put("barcodeOutcome", "error").put("barcodeErrorCode", 207));
    Task<Barcode> failed = client.startScan();
    drain();
    assertFalse(failed.isSuccessful());
    assertTrue(failed.getException() instanceof MlKitException);
    assertEquals(207, ((MlKitException) failed.getException()).getErrorCode());
    assertEquals("Failed to scan code.", failed.getException().getMessage());

    scanner.command(new JSONObject().put("action", "clear"));
    PlayServices.set(PlayServices.State.NONE);
    Task<Barcode> noGms = client.startScan();
    drain();
    assertFalse(noGms.isSuccessful());
    assertTrue(noGms.getException() instanceof MlKitException);
    assertEquals(
        GmsScannerTasks.MLKIT_CODE_SCANNER_UNAVAILABLE,
        ((MlKitException) noGms.getException()).getErrorCode());
  }

  @Test
  public void documentScannerRespectsFormatsPageLimitAndErrorOutcome() throws Exception {
    GmsDocumentScanner client = (GmsDocumentScanner) scanner.createDocumentScanner(loader, null);
    assertNotNull(client);
    assertTrue(PlayServices.isSimulatedApi(client));

    // Default document fixtures must point to real, readable JPEG and PDF files.
    JSONObject initialState = scanner.stateJson();
    String defaultPageUri = initialState.getJSONArray("documentPages").getString(0);
    String defaultPdfUri = initialState.getString("documentPdf");
    java.io.File jpegFile = new java.io.File(java.net.URI.create(defaultPageUri));
    java.io.File pdfFile = new java.io.File(java.net.URI.create(defaultPdfUri));
    assertTrue(jpegFile.isFile() && jpegFile.length() > 0);
    assertTrue(pdfFile.isFile() && pdfFile.length() > 0);

    scanner.command(
        new JSONObject()
            .put("action", "setDocument")
            .put(
                "pages",
                new JSONArray()
                    .put("file:///tmp/p1.jpg")
                    .put("file:///tmp/p2.jpg")
                    .put("file:///tmp/p3.jpg"))
            .put("pdf", "file:///tmp/doc.pdf"));

    // JPEG-only with pageLimit=2, verified directly through SDK GmsDocumentScanningResult accessors
    int jpegOnlyId =
        scanner.recordDocumentResult(new GmsScanner.DocumentScanOptions(true, false, 2));
    GmsDocumentScanningResult result =
        (GmsDocumentScanningResult) scanner.buildDocumentScanningResult(jpegOnlyId, loader);
    assertNotNull(result);
    List<GmsDocumentScanningResult.Page> pages = result.getPages();
    assertNotNull(pages);
    assertEquals(2, pages.size());
    assertEquals("file:///tmp/p1.jpg", scanner.pageImageUriString(pages.get(0)));
    assertEquals("file:///tmp/p2.jpg", scanner.pageImageUriString(pages.get(1)));
    assertNull(result.getPdf());

    // PDF-only, verified directly through SDK GmsDocumentScanningResult.getPdf() / getPageCount()
    int pdfOnlyId =
        scanner.recordDocumentResult(new GmsScanner.DocumentScanOptions(false, true, 5));
    GmsDocumentScanningResult pdfResult =
        (GmsDocumentScanningResult) scanner.buildDocumentScanningResult(pdfOnlyId, loader);
    assertNull(pdfResult.getPages());
    GmsDocumentScanningResult.Pdf pdf = pdfResult.getPdf();
    assertNotNull(pdf);
    assertEquals("file:///tmp/doc.pdf", scanner.pdfUriString(pdf));
    assertEquals(3, pdf.getPageCount());

    // Error outcome fails getStartScanIntent task
    scanner.command(new JSONObject().put("documentOutcome", "error"));
    Task<IntentSender> failed = client.getStartScanIntent(null);
    drain();
    assertFalse(failed.isSuccessful());
    assertTrue(failed.getException() instanceof MlKitException);
  }

  /** A watch has neither scanner (Wear OS 6): the code scanner's module never comes. */
  @Test
  public void aWatchHasNoScanners() throws Exception {
    String before = System.getProperty("composeai.simulator.formFactor");
    System.setProperty("composeai.simulator.formFactor", "wear");
    try {
      GmsBarcodeScanner codes = (GmsBarcodeScanner) scanner.createBarcodeScanner(loader, null);
      GmsDocumentScanner documents =
          (GmsDocumentScanner) scanner.createDocumentScanner(loader, null);
      Task<Barcode> scan = codes.startScan();
      Task<IntentSender> document = documents.getStartScanIntent(null);
      drain();
      MlKitException codeError = (MlKitException) scan.getException();
      assertEquals(200, codeError.getErrorCode());
      assertEquals("Waiting for the Barcode UI module to be downloaded.", codeError.getMessage());
      MlKitException documentError = (MlKitException) document.getException();
      assertEquals(14, documentError.getErrorCode());
      assertEquals(
          "Feature not available in the current version of the Google Play services",
          documentError.getMessage());
    } finally {
      if (before == null) System.clearProperty("composeai.simulator.formFactor");
      else System.setProperty("composeai.simulator.formFactor", before);
    }
  }
}
