package ee.schimke.composeai.simulator.gms.scanner;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The code scanner control panel's controls, each named for the {@code scanner} command field it
 * sets. No Android here: the panel previews describe it from this.
 */
public final class GmsScannerControlsSpec {
  /** The barcode formats the {@code scanner} command accepts by name. */
  static final String[] FORMATS = {
    "QR_CODE", "EAN_13", "EAN_8", "UPC_A", "UPC_E", "CODE_128", "CODE_39", "CODE_93", "CODABAR",
    "DATA_MATRIX", "ITF", "PDF417", "AZTEC"
  };

  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-scanner",
          "Code scanner",
          65,
          Arrays.asList(
              ControlSpec.text("barcodeValue", "Next barcode value", 500).inGroup("Barcode"),
              ControlSpec.choice("barcodeFormat", "Barcode format", FORMATS).inGroup("Barcode"),
              ControlSpec.choice("barcodeOutcome", "Next barcode scan", "ok", "canceled", "error")
                  .inGroup("Barcode"),
              ControlSpec.choice("documentOutcome", "Next document scan", "ok", "canceled", "error")
                  .inGroup("Document"),
              ControlSpec.integer("documentPageCount", "Document page count", 0, 100)
                  .inGroup("Document"),
              ControlSpec.status("queued", "Queued barcodes"),
              ControlSpec.status("scans", "Scans"),
              ControlSpec.action("clear", "Reset")));

  private GmsScannerControlsSpec() {}
}
