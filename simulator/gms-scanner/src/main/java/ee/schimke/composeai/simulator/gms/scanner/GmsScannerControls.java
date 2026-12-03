package ee.schimke.composeai.simulator.gms.scanner;

import ee.schimke.composeai.simulator.plugin.CommandControlPanel;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The code scanner control panel, over the {@code scanner} command: what the next barcode and
 * document scans return.
 */
final class GmsScannerControls extends CommandControlPanel {
  private final GmsScanner engine;

  GmsScannerControls(GmsScanner engine) {
    super(GmsScannerControlsSpec.SPEC);
    this.engine = engine;
  }

  @Override
  protected JSONObject describe() throws Exception {
    return engine.stateJson();
  }

  @Override
  protected void command(JSONObject payload) throws Exception {
    // The command reads barcodeFormat only alongside barcodeValue: keep the current value.
    if (payload.has("barcodeFormat") && !payload.has("barcodeValue")) {
      payload.put("barcodeValue", engine.stateJson().optString("barcodeValue"));
    }
    engine.command(payload);
  }

  @Override
  protected JSONObject derived(JSONObject described) throws JSONException {
    JSONObject out =
        new JSONObject()
            .put("documentPageCount", engine.documentPageCount())
            .put("queued", String.valueOf(described.optInt("queuedBarcodes")))
            .put("scans", String.valueOf(described.optInt("scanCount")));
    String format = formatName(described.optInt("barcodeFormat"));
    if (format != null) out.put("barcodeFormat", format);
    return out;
  }

  @Override
  public boolean isActive() {
    return engine.scanCount() > 0 || engine.pendingDocumentScanCount() > 0;
  }

  /** The format's name among the panel's options, or null for a format it doesn't offer. */
  private static String formatName(int format) {
    switch (format) {
      case GmsScanner.FORMAT_QR_CODE:
        return "QR_CODE";
      case GmsScanner.FORMAT_EAN_13:
        return "EAN_13";
      case GmsScanner.FORMAT_EAN_8:
        return "EAN_8";
      case GmsScanner.FORMAT_UPC_A:
        return "UPC_A";
      case GmsScanner.FORMAT_UPC_E:
        return "UPC_E";
      case GmsScanner.FORMAT_CODE_128:
        return "CODE_128";
      case GmsScanner.FORMAT_CODE_39:
        return "CODE_39";
      case GmsScanner.FORMAT_CODE_93:
        return "CODE_93";
      case GmsScanner.FORMAT_CODABAR:
        return "CODABAR";
      case GmsScanner.FORMAT_DATA_MATRIX:
        return "DATA_MATRIX";
      case GmsScanner.FORMAT_ITF:
        return "ITF";
      case GmsScanner.FORMAT_PDF417:
        return "PDF417";
      case GmsScanner.FORMAT_AZTEC:
        return "AZTEC";
      default:
        return null;
    }
  }
}
