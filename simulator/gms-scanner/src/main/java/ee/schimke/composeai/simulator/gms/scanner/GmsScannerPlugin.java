package ee.schimke.composeai.simulator.gms.scanner;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGmsBarcodeScanning;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanning;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningPage;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningPdf;
import ee.schimke.composeai.simulator.shadows.gms.ShadowGmsDocumentScanningResult;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Code Scanner and ML Kit Document Scanner. */
public final class GmsScannerPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsScanner engine;

  @Override
  public String id() {
    return "gms-scanner";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(
            ShadowGmsBarcodeScanning.GMS_BARCODE_SCANNING, SHADOW_PKG + "ShadowGmsBarcodeScanning")
        .addShadow(
            ShadowGmsDocumentScanning.GMS_DOCUMENT_SCANNING,
            SHADOW_PKG + "ShadowGmsDocumentScanning")
        .addShadow(
            ShadowGmsDocumentScanningResult.GMS_DOCUMENT_SCANNING_RESULT,
            SHADOW_PKG + "ShadowGmsDocumentScanningResult")
        .addShadow(
            ShadowGmsDocumentScanningPage.GMS_DOCUMENT_SCANNING_PAGE,
            SHADOW_PKG + "ShadowGmsDocumentScanningPage")
        .addShadow(
            ShadowGmsDocumentScanningPdf.GMS_DOCUMENT_SCANNING_PDF,
            SHADOW_PKG + "ShadowGmsDocumentScanningPdf");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = GmsScanner.install(context.application(), context);
    context.addControlPanel(new GmsScannerControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("scanner");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsScanner current = engine != null ? engine : GmsScanner.current();
    return current != null ? current.command(payload) : null;
  }
}
