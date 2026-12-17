package ee.schimke.composeai.simulator.gms.scanner;

import android.app.Activity;
import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.content.IntentSender;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import ee.schimke.composeai.simulator.Navigator;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Array;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.nio.charset.StandardCharsets;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Queue;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONArray;
import org.json.JSONObject;
import sun.misc.Unsafe;

/**
 * Stateful simulation engine for Google Code Scanner ({@code
 * com.google.mlkit.vision.codescanner.GmsBarcodeScanner}) and ML Kit Document Scanner ({@code
 * com.google.mlkit.vision.documentscanner.GmsDocumentScanner}).
 *
 * <p>Controlled via the simulator {@code scanner} command to queue scripted QR/barcode results,
 * toggle cancel/error outcomes, and configure scanned document page/PDF URIs without camera
 * hardware.
 */
public final class GmsScanner {

  public static final int FORMAT_ALL_FORMATS = 0;
  public static final int FORMAT_CODE_128 = 1;
  public static final int FORMAT_CODE_39 = 2;
  public static final int FORMAT_CODE_93 = 4;
  public static final int FORMAT_CODABAR = 8;
  public static final int FORMAT_DATA_MATRIX = 16;
  public static final int FORMAT_EAN_13 = 32;
  public static final int FORMAT_EAN_8 = 64;
  public static final int FORMAT_ITF = 128;
  public static final int FORMAT_QR_CODE = 256;
  public static final int FORMAT_UPC_A = 512;
  public static final int FORMAT_UPC_E = 1024;
  public static final int FORMAT_PDF417 = 2048;
  public static final int FORMAT_AZTEC = 4096;

  public static final int TYPE_UNKNOWN = 0;
  public static final int TYPE_CONTACT_INFO = 1;
  public static final int TYPE_EMAIL = 2;
  public static final int TYPE_ISBN = 3;
  public static final int TYPE_PHONE = 4;
  public static final int TYPE_PRODUCT = 5;
  public static final int TYPE_SMS = 6;
  public static final int TYPE_TEXT = 7;
  public static final int TYPE_URL = 8;
  public static final int TYPE_WIFI = 9;
  public static final int TYPE_GEO = 10;
  public static final int TYPE_CALENDAR_EVENT = 11;
  public static final int TYPE_DRIVER_LICENSE = 12;

  public static final int RESULT_FORMAT_JPEG = 101;
  public static final int RESULT_FORMAT_PDF = 102;

  private static final String ACTION_DOCUMENT_SCAN =
      "ee.schimke.composeai.simulator.GMS_DOCUMENT_SCAN";
  static final String EXTRA_SIM_DOC_SCAN_ID = "ee.schimke.composeai.simulator.DOC_SCAN_RESULT_ID";

  static {
    PlayServices.registerSimulatedApi(GmsScanner::isScannerClient);
  }

  static boolean isScannerClient(Object api) {
    if (api == null) return false;
    for (Class<?> iface : api.getClass().getInterfaces()) {
      String name = iface.getName();
      if ("com.google.mlkit.vision.codescanner.GmsBarcodeScanner".equals(name)
          || "com.google.mlkit.vision.documentscanner.GmsDocumentScanner".equals(name)) {
        return true;
      }
    }
    return false;
  }

  public static final class BarcodeSpec {
    public final String rawValue;
    public final String displayValue;
    public final int format;
    public final int valueType;

    public BarcodeSpec(String rawValue, String displayValue, int format, int valueType) {
      this.rawValue = rawValue;
      this.displayValue = displayValue != null ? displayValue : rawValue;
      this.format = format;
      this.valueType = valueType;
    }
  }

  public static final class DocumentScanOptions {
    public final boolean includeJpeg;
    public final boolean includePdf;
    public final int pageLimit;

    public DocumentScanOptions(boolean includeJpeg, boolean includePdf, int pageLimit) {
      this.includeJpeg = includeJpeg;
      this.includePdf = includePdf;
      this.pageLimit = pageLimit > 0 ? pageLimit : Integer.MAX_VALUE;
    }
  }

  public static final class DocumentResultData {
    public final List<String> pageUris; // null when JPEG not requested
    public final String pdfUri; // null when PDF not requested
    public final int pdfPageCount;

    public DocumentResultData(List<String> pageUris, String pdfUri, int pdfPageCount) {
      this.pageUris = pageUris;
      this.pdfUri = pdfUri;
      this.pdfPageCount = pdfPageCount;
    }
  }

  private static volatile GmsScanner active;

  private final Application app;
  private final Executor main;
  @FunctionalInterface
  private interface ResultDeliverer {
    void deliver(Activity requester, int requestCode, int resultCode, Intent data);
  }

  private volatile ResultDeliverer resultDeliverer;
  private volatile Navigator attachedNavigator;

  private final Queue<BarcodeSpec> barcodeQueue = new ArrayDeque<>();
  /** What a scan returns unless the {@code scanner} command or {@code --state} queues another. */
  public static final String DEFAULT_BARCODE_VALUE = "https://example.com/sim-qr";

  private volatile BarcodeSpec defaultBarcode =
      new BarcodeSpec(DEFAULT_BARCODE_VALUE, DEFAULT_BARCODE_VALUE, FORMAT_QR_CODE, TYPE_URL);
  private volatile String barcodeOutcome = "ok"; // ok, canceled, error
  private volatile int barcodeErrorCode = GmsScannerTasks.MLKIT_INTERNAL;

  private volatile String documentOutcome = "ok"; // ok, canceled, error
  private volatile int documentErrorCode = GmsScannerTasks.MLKIT_INTERNAL;
  private final List<String> documentPages = Collections.synchronizedList(new ArrayList<>());
  private volatile String documentPdfUri;
  private volatile int documentPageCount = 0;

  private final AtomicInteger scanCount = new AtomicInteger();
  private final AtomicInteger documentScanSeq = new AtomicInteger(1);
  private final Map<IntentSender, DocumentScanOptions> pendingDocumentScans =
      new ConcurrentHashMap<>();
  private final Map<Integer, DocumentResultData> documentResultsById = new ConcurrentHashMap<>();

  private final Map<Object, DocumentResultData> resultInstances =
      Collections.synchronizedMap(new WeakHashMap<>());
  private final Map<Object, String> pageInstances =
      Collections.synchronizedMap(new WeakHashMap<>());
  private final Map<Object, DocumentResultData> pdfInstances =
      Collections.synchronizedMap(new WeakHashMap<>());

  private GmsScanner(Application app, Executor main) {
    this.app = app;
    this.main = main;
    resetDefaultDocumentFixtures();
    // The launch state's section, now: before Application.onCreate, so the app's first read sees it.
    baseline.apply(this::handle);
  }

  /** This engine's {@code --state} section; a {@code clear} returns to it. */
  private final ee.schimke.composeai.simulator.EngineBaseline baseline =
      ee.schimke.composeai.simulator.EngineBaseline.take("scanner");

  /**
   * Points the document scanner back at its default page and PDF. Their files are written only when
   * something reads them ({@link #writeDefaultFixtures}), not at every launch of every app.
   */
  private void resetDefaultDocumentFixtures() {
    String jpegUri = fixtureUri(DEFAULT_JPEG);
    String pdfUri = fixtureUri(DEFAULT_PDF);
    synchronized (documentPages) {
      documentPages.clear();
      documentPages.add(jpegUri);
    }
    documentPdfUri = pdfUri;
  }

  private java.io.File fixtureDir() {
    java.io.File base = null;
    if (app != null) {
      try {
        base = app.getCacheDir();
      } catch (RuntimeException ignored) {
      }
    }
    if (base == null) {
      base = new java.io.File(System.getProperty("java.io.tmpdir", "/tmp"));
    }
    return new java.io.File(base, "sim-scanner");
  }

  private static final String DEFAULT_JPEG = "page-1.jpg";
  private static final String DEFAULT_PDF = "document.pdf";

  private String fixtureUri(String name) {
    return new java.io.File(fixtureDir(), name).toURI().toString();
  }

  /** Writes the default page and PDF, where they are missing, before a result or state names them. */
  private void writeDefaultFixtures() {
    ensureDefaultJpegFixture();
    ensureDefaultPdfFixture();
  }

  private String ensureDefaultJpegFixture() {
    // Minimal valid 1x1 JPEG image (SOI + APP0 + DQT + SOF0 + DHT + SOS + EOI).
    byte[] jpeg =
        new byte[] {
          (byte) 0xFF, (byte) 0xD8, (byte) 0xFF, (byte) 0xE0, 0x00, 0x10, 0x4A, 0x46, 0x49, 0x46,
          0x00, 0x01, 0x01, 0x00, 0x00, 0x01, 0x00, 0x01, 0x00, 0x00, (byte) 0xFF, (byte) 0xDB,
          0x00, 0x43, 0x00, 0x03, 0x02, 0x02, 0x03, 0x02, 0x02, 0x03, 0x03, 0x03, 0x03, 0x04,
          0x03, 0x03, 0x04, 0x05, 0x08, 0x05, 0x05, 0x04, 0x04, 0x05, 0x0A, 0x07, 0x07, 0x06,
          0x08, 0x0C, 0x0A, 0x0C, 0x0C, 0x0B, 0x0A, 0x0B, 0x0B, 0x0D, 0x0E, 0x12, 0x10, 0x0D,
          0x0E, 0x11, 0x0E, 0x0B, 0x0B, 0x10, 0x16, 0x10, 0x11, 0x13, 0x14, 0x15, 0x15, 0x15,
          0x0C, 0x0F, 0x17, 0x18, 0x16, 0x14, 0x18, 0x12, 0x14, 0x15, 0x14, (byte) 0xFF,
          (byte) 0xC0, 0x00, 0x0B, 0x08, 0x00, 0x01, 0x00, 0x01, 0x01, 0x01, 0x11, 0x00,
          (byte) 0xFF, (byte) 0xC4, 0x00, 0x14, 0x00, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
          0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x09, (byte) 0xFF, (byte) 0xC4,
          0x00, 0x14, 0x10, 0x01, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00,
          0x00, 0x00, 0x00, 0x00, 0x00, 0x00, (byte) 0xFF, (byte) 0xDA, 0x00, 0x08, 0x01, 0x01,
          0x00, 0x00, 0x3F, 0x00, 0x37, (byte) 0xFF, (byte) 0xD9
        };
    return writeFixture(DEFAULT_JPEG, jpeg);
  }

  private String ensureDefaultPdfFixture() {
    byte[] pdf =
        ("%PDF-1.4\n"
                + "1 0 obj<</Type/Catalog/Pages 2 0 R>>endobj\n"
                + "2 0 obj<</Type/Pages/Count 1/Kids[3 0 R]>>endobj\n"
                + "3 0 obj<</Type/Page/MediaBox[0 0 612 792]/Parent 2 0 R>>endobj\n"
                + "trailer<</Root 1 0 R>>\n"
                + "%%EOF\n")
            .getBytes(StandardCharsets.US_ASCII);
    return writeFixture(DEFAULT_PDF, pdf);
  }

  private String writeFixture(String name, byte[] bytes) {
    java.io.File out = new java.io.File(fixtureDir(), name);
    try {
      out.getParentFile().mkdirs();
      if (!out.isFile() || out.length() == 0) {
        try (java.io.FileOutputStream fos = new java.io.FileOutputStream(out)) {
          fos.write(bytes);
        }
      }
    } catch (java.io.IOException ignored) {
    }
    return out.toURI().toString();
  }

  public static GmsScanner install(Application app, Navigator navigator) {
    GmsScanner engine = installEngine(app);
    if (navigator != null) {
      engine.resultDeliverer = navigator::deliverResult;
      if (engine.attachedNavigator != navigator) {
        engine.attachedNavigator = navigator;
        GmsScanner finalEngine = engine;
        navigator.addIntentSenderHandler(
            (sender, requestCode, requester) ->
                finalEngine.handleDocumentIntentSender(sender, requestCode, requester));
      }
    }
    return engine;
  }

  public static GmsScanner install(
      Application app, ee.schimke.composeai.simulator.plugin.PluginSessionContext context) {
    GmsScanner engine = installEngine(app);
    if (context != null) {
      engine.resultDeliverer = context::deliverActivityResult;
      GmsScanner finalEngine = engine;
      context.addIntentSenderHandler(
          (sender, requestCode, requester) ->
              finalEngine.handleDocumentIntentSender(sender, requestCode, requester));
    }
    return engine;
  }

  private static GmsScanner installEngine(Application app) {
    GmsScanner engine = active;
    if (engine == null || engine.app != app) {
      Handler handler = new Handler(Looper.getMainLooper());
      engine = new GmsScanner(app, handler::post);
      active = engine;
    }
    return engine;
  }

  public static GmsScanner installForTest(Executor main) {
    GmsScanner engine = new GmsScanner(null, main);
    active = engine;
    return engine;
  }

  public static GmsScanner current() {
    return active;
  }

  public static void resetCurrent() {
    active = null;
  }

  public int scanCount() {
    return scanCount.get();
  }

  /** The page count the next document scan reports; 0 means the number of pages. */
  public int documentPageCount() {
    return documentPageCount;
  }

  /** Document scans the app has started and not yet launched or finished. */
  public int pendingDocumentScanCount() {
    return pendingDocumentScans.size();
  }

  // ---------------------------------------------------------------------------
  // Google Code Scanner
  // ---------------------------------------------------------------------------

  public Object createBarcodeScanner(ClassLoader loader, Object options) {
    int allowedFormats = extractAllowedBarcodeFormats(options);
    try {
      Class<?> iface =
          Class.forName("com.google.mlkit.vision.codescanner.GmsBarcodeScanner", false, loader);
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (proxy, method, args) -> {
            String name = method.getName();
            switch (name) {
              case "toString":
                return "SimulatorGmsBarcodeScanner";
              case "hashCode":
                return System.identityHashCode(proxy);
              case "equals":
                return args != null && args.length == 1 && proxy == args[0];
              case "startScan":
                return handleStartBarcodeScan(loader, allowedFormats);
              case "getOptionalFeatures":
                return emptyFeatureArray(loader);
              default:
                return defaultReturn(method.getReturnType());
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object handleStartBarcodeScan(ClassLoader loader, int allowedFormats) {
    Exception psErr =
        GmsScannerTasks.playServicesError(loader, GmsScannerTasks.MLKIT_CODE_SCANNER_UNAVAILABLE);
    if (psErr != null) {
      return GmsScannerTasks.deferredFailure(loader, main, psErr);
    }
    if (ee.schimke.composeai.simulator.PlayServices.onWatch()) {
      // A watch never gets the scanner's UI module (Wear OS 6).
      return GmsScannerTasks.deferredFailure(
          loader,
          main,
          GmsScannerTasks.mlKitException(
              loader,
              "Waiting for the Barcode UI module to be downloaded.",
              GmsScannerTasks.MLKIT_CODE_SCANNER_UNAVAILABLE));
    }
    scanCount.incrementAndGet();
    switch (barcodeOutcome) {
      case "canceled":
        return GmsScannerTasks.canceledTask(loader);
      case "error":
        // Play services' scanner answers Back with INTERNAL (13) and this message; its close
        // button cancels the task instead ("canceled").
        return GmsScannerTasks.deferredFailure(
            loader,
            main,
            GmsScannerTasks.mlKitException(loader, "Failed to scan code.", barcodeErrorCode));
      default:
        BarcodeSpec spec;
        synchronized (barcodeQueue) {
          spec = barcodeQueue.isEmpty() ? defaultBarcode : barcodeQueue.poll();
        }
        int effectiveFormat =
            (allowedFormats != FORMAT_ALL_FORMATS && (spec.format & allowedFormats) == 0)
                ? Integer.lowestOneBit(allowedFormats)
                : spec.format;
        BarcodeSpec effective =
            effectiveFormat == spec.format
                ? spec
                : new BarcodeSpec(spec.rawValue, spec.displayValue, effectiveFormat, spec.valueType);
        Object barcode = createBarcode(loader, effective);
        return GmsScannerTasks.deferredResult(loader, main, barcode);
    }
  }

  private static Object createBarcode(ClassLoader loader, BarcodeSpec spec) {
    try {
      Class<?> barcodeCls =
          Class.forName("com.google.mlkit.vision.barcode.common.Barcode", false, loader);
      Class<?> sourceIface = null;
      try {
        sourceIface =
            Class.forName(
                "com.google.mlkit.vision.barcode.common.internal.BarcodeSource", false, loader);
      } catch (ClassNotFoundException ignored) {
      }
      if (sourceIface != null && sourceIface.isInterface()) {
        Object source =
            Proxy.newProxyInstance(
                loader,
                new Class<?>[] {sourceIface},
                (p, m, a) -> {
                  switch (m.getName()) {
                    case "getRawValue":
                      return spec.rawValue;
                    case "getDisplayValue":
                      return spec.displayValue;
                    case "getFormat":
                      return spec.format;
                    case "getValueType":
                      return spec.valueType;
                    case "getRawBytes":
                      return spec.rawValue != null
                          ? spec.rawValue.getBytes(StandardCharsets.UTF_8)
                          : new byte[0];
                    default:
                      return defaultReturn(m.getReturnType());
                  }
                });
        for (Constructor<?> ctor : barcodeCls.getDeclaredConstructors()) {
          Class<?>[] pts = ctor.getParameterTypes();
          if (pts.length == 1 && pts[0].isAssignableFrom(sourceIface)) {
            ctor.setAccessible(true);
            return ctor.newInstance(source);
          }
          if (pts.length == 2 && pts[0].isAssignableFrom(sourceIface)) {
            ctor.setAccessible(true);
            return ctor.newInstance(source, null);
          }
        }
      }
      // Fallback for minimal test stubs that declare Barcode(String, String, int, int).
      for (Constructor<?> ctor : barcodeCls.getDeclaredConstructors()) {
        Class<?>[] pts = ctor.getParameterTypes();
        if (pts.length == 4
            && pts[0] == String.class
            && pts[1] == String.class
            && pts[2] == int.class
            && pts[3] == int.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(spec.rawValue, spec.displayValue, spec.format, spec.valueType);
        }
      }
      return null;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static int extractAllowedBarcodeFormats(Object options) {
    if (options == null) return FORMAT_ALL_FORMATS;
    for (String methodName : new String[] {"getBarcodeFormats", "zza"}) {
      try {
        Method m = options.getClass().getMethod(methodName);
        if (m.getParameterCount() == 0 && m.getReturnType() == int.class) {
          m.setAccessible(true);
          return (Integer) m.invoke(options);
        }
      } catch (ReflectiveOperationException ignored) {
      }
    }
    return FORMAT_ALL_FORMATS;
  }

  // ---------------------------------------------------------------------------
  // ML Kit Document Scanner
  // ---------------------------------------------------------------------------

  public Object createDocumentScanner(ClassLoader loader, Object options) {
    DocumentScanOptions scanOptions = extractDocumentOptions(options);
    try {
      Class<?> iface =
          Class.forName(
              "com.google.mlkit.vision.documentscanner.GmsDocumentScanner", false, loader);
      return Proxy.newProxyInstance(
          loader,
          new Class<?>[] {iface},
          (proxy, method, args) -> {
            String name = method.getName();
            switch (name) {
              case "toString":
                return "SimulatorGmsDocumentScanner";
              case "hashCode":
                return System.identityHashCode(proxy);
              case "equals":
                return args != null && args.length == 1 && proxy == args[0];
              case "getStartScanIntent":
                return handleGetStartScanIntent(loader, scanOptions);
              case "getOptionalFeatures":
                return emptyFeatureArray(loader);
              default:
                return defaultReturn(method.getReturnType());
            }
          });
    } catch (ClassNotFoundException e) {
      return null;
    }
  }

  private Object handleGetStartScanIntent(ClassLoader loader, DocumentScanOptions options) {
    Exception psErr =
        GmsScannerTasks.playServicesError(loader, GmsScannerTasks.MLKIT_UNAVAILABLE);
    if (psErr != null) {
      return GmsScannerTasks.deferredFailure(loader, main, psErr);
    }
    if (ee.schimke.composeai.simulator.PlayServices.onWatch()) {
      // A watch's Play services has no document scanner (Wear OS 6).
      return GmsScannerTasks.deferredFailure(
          loader,
          main,
          GmsScannerTasks.mlKitException(
              loader,
              "Feature not available in the current version of the Google Play services",
              GmsScannerTasks.MLKIT_UNAVAILABLE));
    }
    if ("error".equals(documentOutcome)) {
      return GmsScannerTasks.deferredFailure(
          loader,
          main,
          GmsScannerTasks.mlKitException(
              loader, "Simulated document scan error", documentErrorCode));
    }
    int seq = documentScanSeq.getAndIncrement();
    IntentSender sender = null;
    if (app != null) {
      Intent scanIntent = new Intent(ACTION_DOCUMENT_SCAN).putExtra(EXTRA_SIM_DOC_SCAN_ID, seq);
      PendingIntent pi =
          PendingIntent.getActivity(
              app,
              seq,
              scanIntent,
              PendingIntent.FLAG_UPDATE_CURRENT | PendingIntent.FLAG_IMMUTABLE);
      sender = pi.getIntentSender();
      pendingDocumentScans.put(sender, options);
    }
    return GmsScannerTasks.deferredResult(loader, main, sender);
  }

  private boolean handleDocumentIntentSender(
      IntentSender sender, int requestCode, Activity requester) {
    DocumentScanOptions options = pendingDocumentScans.remove(sender);
    if (options == null) return false;
    ResultDeliverer deliverer = this.resultDeliverer;
    if (deliverer == null || requester == null) return true;
    scanCount.incrementAndGet();
    if ("canceled".equals(documentOutcome)) {
      main.execute(
          () -> deliverer.deliver(requester, requestCode, Activity.RESULT_CANCELED, new Intent()));
      return true;
    }
    int resultId = recordDocumentResult(options);
    main.execute(
        () -> {
          Intent data = new Intent().putExtra(EXTRA_SIM_DOC_SCAN_ID, resultId);
          deliverer.deliver(requester, requestCode, Activity.RESULT_OK, data);
        });
    return true;
  }

  /**
   * Builds and stores a {@link DocumentResultData} respecting {@code options}, returning its token
   * ID. Exposed package-private for plain-JVM unit tests that exercise {@link
   * #buildDocumentScanningResult(int, ClassLoader)} without Robolectric {@code PendingIntent}.
   */
  int recordDocumentResult(DocumentScanOptions options) {
    writeDefaultFixtures();
    List<String> snapshot;
    synchronized (documentPages) {
      snapshot = new ArrayList<>(documentPages);
    }
    if (snapshot.size() > options.pageLimit) {
      snapshot = new ArrayList<>(snapshot.subList(0, options.pageLimit));
    }
    List<String> jpegPages = options.includeJpeg ? snapshot : null;
    String pdf = options.includePdf ? documentPdfUri : null;
    int pageCount = documentPageCount > 0 ? documentPageCount : snapshot.size();
    int id = documentScanSeq.getAndIncrement();
    documentResultsById.put(id, new DocumentResultData(jpegPages, pdf, pageCount));
    return id;
  }

  public Object fromActivityResultIntent(Intent intent, ClassLoader loader) {
    if (intent == null || !intent.hasExtra(EXTRA_SIM_DOC_SCAN_ID)) return null;
    int id = intent.getIntExtra(EXTRA_SIM_DOC_SCAN_ID, -1);
    return buildDocumentScanningResult(id, loader);
  }

  public Object buildDocumentScanningResult(int resultId, ClassLoader loader) {
    DocumentResultData data = documentResultsById.get(resultId);
    if (data == null) return null;
    List<Object> pages = buildPagesList(data, loader);
    Object pdf = buildPdfInstance(data, loader);
    Object result =
        constructConcreteResult(
            "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult",
            new String[] {"AutoValue_GmsDocumentScanningResult", "zzd", "zze", "zzf", "zzg", "zza"},
            loader,
            pages,
            pdf);
    if (result != null) {
      resultInstances.put(result, data);
    }
    return result;
  }

  public List<Object> pagesForResult(Object resultInstance, ClassLoader loader) {
    DocumentResultData data = resultInstances.get(resultInstance);
    if (data == null || data.pageUris == null) return null;
    return buildPagesList(data, loader);
  }

  public Object pdfForResult(Object resultInstance, ClassLoader loader) {
    DocumentResultData data = resultInstances.get(resultInstance);
    if (data == null || data.pdfUri == null) return null;
    return buildPdfInstance(data, loader);
  }

  private List<Object> buildPagesList(DocumentResultData data, ClassLoader loader) {
    if (data.pageUris == null) return null;
    List<Object> pages = new ArrayList<>(data.pageUris.size());
    for (String uri : data.pageUris) {
      Object page =
          constructConcretePage(
              "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult$Page",
              new String[] {
                "AutoValue_GmsDocumentScanningResult_Page", "zzb", "zzc", "zzd", "zze", "zzf"
              },
              loader,
              parseUriSafe(uri));
      if (page != null) {
        pageInstances.put(page, uri);
        pages.add(page);
      }
    }
    return pages;
  }

  private Object buildPdfInstance(DocumentResultData data, ClassLoader loader) {
    if (data.pdfUri == null) return null;
    Object pdf =
        constructConcretePdf(
            "com.google.mlkit.vision.documentscanner.GmsDocumentScanningResult$Pdf",
            new String[] {
              "AutoValue_GmsDocumentScanningResult_Pdf", "zzc", "zzd", "zze", "zzf", "zzg"
            },
            loader,
            parseUriSafe(data.pdfUri),
            data.pdfPageCount);
    if (pdf != null) {
      pdfInstances.put(pdf, data);
    }
    return pdf;
  }

  private static Uri parseUriSafe(String uri) {
    if (uri == null) return null;
    try {
      return Uri.parse(uri);
    } catch (RuntimeException ignored) {
      return null;
    }
  }

  public Uri pageImageUri(Object pageInstance) {
    String uri = pageInstances.get(pageInstance);
    return parseUriSafe(uri);
  }

  public String pageImageUriString(Object pageInstance) {
    return pageInstances.get(pageInstance);
  }

  public Uri pdfUri(Object pdfInstance) {
    DocumentResultData data = pdfInstances.get(pdfInstance);
    return data != null ? parseUriSafe(data.pdfUri) : null;
  }

  public String pdfUriString(Object pdfInstance) {
    DocumentResultData data = pdfInstances.get(pdfInstance);
    return data != null ? data.pdfUri : null;
  }

  public int pdfPageCount(Object pdfInstance) {
    DocumentResultData data = pdfInstances.get(pdfInstance);
    return data != null ? data.pdfPageCount : 0;
  }

  private static DocumentScanOptions extractDocumentOptions(Object options) {
    if (options == null) return new DocumentScanOptions(true, true, Integer.MAX_VALUE);
    boolean includeJpeg = false;
    boolean includePdf = false;
    boolean foundFormats = false;
    int pageLimit = Integer.MAX_VALUE;
    for (Method m : options.getClass().getMethods()) {
      if (m.getParameterCount() != 0) continue;
      String name = m.getName();
      try {
        if ((name.equals("getResultFormats") || name.equals("zze"))
            && m.getReturnType() == int[].class) {
          int[] formats = (int[]) m.invoke(options);
          if (formats != null && formats.length > 0) {
            foundFormats = true;
            for (int f : formats) {
              if (f == RESULT_FORMAT_JPEG) includeJpeg = true;
              if (f == RESULT_FORMAT_PDF) includePdf = true;
            }
          }
        } else if ((name.equals("getPageLimit") || name.equals("zza"))
            && m.getReturnType() == int.class) {
          int limit = (Integer) m.invoke(options);
          if (limit > 0) pageLimit = limit;
        }
      } catch (ReflectiveOperationException ignored) {
      }
    }
    if (!foundFormats) {
      includeJpeg = true;
      includePdf = true;
    }
    return new DocumentScanOptions(includeJpeg, includePdf, pageLimit);
  }

  private static Class<?> resolveConcreteClass(
      String baseClassName, String[] candidateSimpleNames, ClassLoader loader) {
    try {
      Class<?> base = Class.forName(baseClassName, false, loader);
      if (!Modifier.isAbstract(base.getModifiers())) return base;
      String pkg = base.getPackage() != null ? base.getPackage().getName() + "." : "";
      for (String simple : candidateSimpleNames) {
        try {
          Class<?> sub = Class.forName(pkg + simple, false, loader);
          if (base.isAssignableFrom(sub) && !Modifier.isAbstract(sub.getModifiers())) {
            return sub;
          }
        } catch (ClassNotFoundException ignored) {
        }
      }
    } catch (Throwable ignored) {
    }
    return null;
  }

  private static Object constructConcreteResult(
      String baseClassName,
      String[] candidates,
      ClassLoader loader,
      List<Object> pages,
      Object pdf) {
    Class<?> target = resolveConcreteClass(baseClassName, candidates, loader);
    if (target == null) return null;
    try {
      for (Constructor<?> ctor : target.getDeclaredConstructors()) {
        Class<?>[] pts = ctor.getParameterTypes();
        if (pts.length == 2 && List.class.isAssignableFrom(pts[0])) {
          ctor.setAccessible(true);
          return ctor.newInstance(pages, pdf);
        }
      }
      Object inst = allocateUninit(target);
      if (inst != null) {
        for (Class<?> c = target; c != null; c = c.getSuperclass()) {
          for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            if (List.class.isAssignableFrom(f.getType())) {
              f.set(inst, pages);
            } else if (pdf != null && f.getType().isInstance(pdf)) {
              f.set(inst, pdf);
            }
          }
        }
      }
      return inst;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Object constructConcretePage(
      String baseClassName, String[] candidates, ClassLoader loader, Uri uri) {
    Class<?> target = resolveConcreteClass(baseClassName, candidates, loader);
    if (target == null) return null;
    try {
      for (Constructor<?> ctor : target.getDeclaredConstructors()) {
        Class<?>[] pts = ctor.getParameterTypes();
        if (pts.length == 1 && Uri.class.isAssignableFrom(pts[0])) {
          ctor.setAccessible(true);
          return ctor.newInstance(uri);
        }
      }
      Object inst = allocateUninit(target);
      if (inst != null) {
        for (Class<?> c = target; c != null; c = c.getSuperclass()) {
          for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (Uri.class.isAssignableFrom(f.getType())) {
              f.setAccessible(true);
              f.set(inst, uri);
              break;
            }
          }
        }
      }
      return inst;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Object constructConcretePdf(
      String baseClassName, String[] candidates, ClassLoader loader, Uri uri, int pageCount) {
    Class<?> target = resolveConcreteClass(baseClassName, candidates, loader);
    if (target == null) return null;
    try {
      for (Constructor<?> ctor : target.getDeclaredConstructors()) {
        Class<?>[] pts = ctor.getParameterTypes();
        if (pts.length == 2 && Uri.class.isAssignableFrom(pts[0]) && pts[1] == int.class) {
          ctor.setAccessible(true);
          return ctor.newInstance(uri, pageCount);
        }
      }
      Object inst = allocateUninit(target);
      if (inst != null) {
        for (Class<?> c = target; c != null; c = c.getSuperclass()) {
          for (Field f : c.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            if (Uri.class.isAssignableFrom(f.getType())) {
              f.set(inst, uri);
            } else if (f.getType() == int.class) {
              f.setInt(inst, pageCount);
            }
          }
        }
      }
      return inst;
    } catch (Throwable ignored) {
      return null;
    }
  }

  private static Object allocateUninit(Class<?> target) throws Exception {
    try {
      Constructor<?> noArg = target.getDeclaredConstructor();
      noArg.setAccessible(true);
      return noArg.newInstance();
    } catch (NoSuchMethodException | InstantiationException ignored) {
    }
    Field f = Unsafe.class.getDeclaredField("theUnsafe");
    f.setAccessible(true);
    Unsafe unsafe = (Unsafe) f.get(null);
    return unsafe.allocateInstance(target);
  }

  // ---------------------------------------------------------------------------
  // Control protocol ("scanner")
  // ---------------------------------------------------------------------------

  public JSONObject command(JSONObject c) {
    return baseline.afterClear(c, handle(c), this::handle);
  }

  private JSONObject handle(JSONObject c) {
    String action = c.optString("action", "");
    if ("clear".equals(action)) {
      synchronized (barcodeQueue) {
        barcodeQueue.clear();
      }
      defaultBarcode =
          new BarcodeSpec(DEFAULT_BARCODE_VALUE, DEFAULT_BARCODE_VALUE, FORMAT_QR_CODE, TYPE_URL);
      barcodeOutcome = "ok";
      barcodeErrorCode = GmsScannerTasks.MLKIT_INTERNAL;
      documentOutcome = "ok";
      documentErrorCode = GmsScannerTasks.MLKIT_INTERNAL;
      resetDefaultDocumentFixtures();
      documentPageCount = 0;
      scanCount.set(0);
      pendingDocumentScans.clear();
      documentResultsById.clear();
      return stateJson();
    }

    if ("scanBarcode".equals(action)) {
      String value = c.optString("value", defaultBarcode.rawValue);
      String display = c.has("displayValue") ? c.optString("displayValue") : value;
      int format = parseBarcodeFormat(c.opt("format"), FORMAT_QR_CODE);
      int valueType = parseBarcodeValueType(c.opt("valueType"), inferValueType(value));
      BarcodeSpec spec = new BarcodeSpec(value, display, format, valueType);
      synchronized (barcodeQueue) {
        barcodeQueue.add(spec);
      }
    }

    if (c.has("barcodeValue")) {
      String value = c.optString("barcodeValue");
      String display = c.has("barcodeDisplayValue") ? c.optString("barcodeDisplayValue") : value;
      int format = parseBarcodeFormat(c.opt("barcodeFormat"), defaultBarcode.format);
      int valueType = parseBarcodeValueType(c.opt("barcodeValueType"), inferValueType(value));
      defaultBarcode = new BarcodeSpec(value, display, format, valueType);
    }
    if (c.has("barcodeOutcome")) {
      barcodeOutcome = c.optString("barcodeOutcome", "ok").toLowerCase();
    }
    if (c.has("barcodeErrorCode")) {
      barcodeErrorCode = c.optInt("barcodeErrorCode", GmsScannerTasks.MLKIT_INTERNAL);
    }

    if ("setDocument".equals(action) || c.has("documentPages") || c.has("pages")) {
      JSONArray pages = c.optJSONArray("documentPages");
      if (pages == null) pages = c.optJSONArray("pages");
      if (pages != null) {
        synchronized (documentPages) {
          documentPages.clear();
          for (int i = 0; i < pages.length(); i++) {
            String uri = pages.optString(i, "");
            if (!uri.isEmpty()) documentPages.add(uri);
          }
        }
      }
    }
    if (c.has("documentPdf") || c.has("pdf")) {
      documentPdfUri =
          c.has("documentPdf") ? c.optString("documentPdf", null) : c.optString("pdf", null);
    }
    if (c.has("documentPageCount") || c.has("pageCount")) {
      documentPageCount =
          c.has("documentPageCount")
              ? c.optInt("documentPageCount", 0)
              : c.optInt("pageCount", 0);
    }
    if (c.has("documentOutcome")) {
      documentOutcome = c.optString("documentOutcome", "ok").toLowerCase();
    }
    if (c.has("documentErrorCode")) {
      documentErrorCode = c.optInt("documentErrorCode", GmsScannerTasks.MLKIT_INTERNAL);
    }

    return stateJson();
  }

  public JSONObject stateJson() {
    writeDefaultFixtures();
    JSONArray pages = new JSONArray();
    synchronized (documentPages) {
      for (String p : documentPages) pages.put(p);
    }
    int queued;
    synchronized (barcodeQueue) {
      queued = barcodeQueue.size();
    }
    try {
      return new JSONObject()
          .put("barcodeOutcome", barcodeOutcome)
          .put("barcodeValue", defaultBarcode.rawValue)
          .put("barcodeFormat", defaultBarcode.format)
          .put("queuedBarcodes", queued)
          .put("documentOutcome", documentOutcome)
          .put("documentPages", pages)
          .put("documentPdf", documentPdfUri != null ? documentPdfUri : JSONObject.NULL)
          .put("scanCount", scanCount.get());
    } catch (org.json.JSONException e) {
      throw new IllegalStateException(e);
    }
  }

  private static int inferValueType(String value) {
    if (value == null) return TYPE_UNKNOWN;
    if (value.startsWith("http://") || value.startsWith("https://")) return TYPE_URL;
    if (value.startsWith("WIFI:")) return TYPE_WIFI;
    if (value.startsWith("mailto:")) return TYPE_EMAIL;
    if (value.startsWith("tel:")) return TYPE_PHONE;
    if (value.startsWith("SMSTO:") || value.startsWith("sms:")) return TYPE_SMS;
    if (value.startsWith("geo:")) return TYPE_GEO;
    return TYPE_TEXT;
  }

  private static int parseBarcodeFormat(Object raw, int fallback) {
    if (raw instanceof Number) return ((Number) raw).intValue();
    if (!(raw instanceof String)) return fallback;
    switch (((String) raw).trim().toUpperCase()) {
      case "QR_CODE":
      case "QR":
        return FORMAT_QR_CODE;
      case "EAN_13":
      case "EAN13":
        return FORMAT_EAN_13;
      case "EAN_8":
      case "EAN8":
        return FORMAT_EAN_8;
      case "UPC_A":
      case "UPCA":
        return FORMAT_UPC_A;
      case "UPC_E":
      case "UPCE":
        return FORMAT_UPC_E;
      case "CODE_128":
      case "CODE128":
        return FORMAT_CODE_128;
      case "CODE_39":
      case "CODE39":
        return FORMAT_CODE_39;
      case "CODE_93":
      case "CODE93":
        return FORMAT_CODE_93;
      case "CODABAR":
        return FORMAT_CODABAR;
      case "DATA_MATRIX":
        return FORMAT_DATA_MATRIX;
      case "ITF":
        return FORMAT_ITF;
      case "PDF417":
        return FORMAT_PDF417;
      case "AZTEC":
        return FORMAT_AZTEC;
      default:
        return fallback;
    }
  }

  private static int parseBarcodeValueType(Object raw, int fallback) {
    if (raw instanceof Number) return ((Number) raw).intValue();
    if (!(raw instanceof String)) return fallback;
    switch (((String) raw).trim().toUpperCase()) {
      case "URL":
        return TYPE_URL;
      case "TEXT":
        return TYPE_TEXT;
      case "WIFI":
        return TYPE_WIFI;
      case "EMAIL":
        return TYPE_EMAIL;
      case "PHONE":
        return TYPE_PHONE;
      case "PRODUCT":
        return TYPE_PRODUCT;
      case "SMS":
        return TYPE_SMS;
      case "CONTACT_INFO":
        return TYPE_CONTACT_INFO;
      case "ISBN":
        return TYPE_ISBN;
      case "GEO":
        return TYPE_GEO;
      default:
        return fallback;
    }
  }

  private static Object emptyFeatureArray(ClassLoader loader) {
    try {
      Class<?> featureCls =
          Class.forName("com.google.android.gms.common.Feature", false, loader);
      return Array.newInstance(featureCls, 0);
    } catch (ClassNotFoundException e) {
      return new Object[0];
    }
  }

  private static Object defaultReturn(Class<?> returnType) {
    if (returnType == boolean.class) return false;
    if (returnType == int.class) return 0;
    if (returnType == long.class) return 0L;
    if (returnType == double.class) return 0.0;
    if (returnType == float.class) return 0f;
    return null;
  }
}
