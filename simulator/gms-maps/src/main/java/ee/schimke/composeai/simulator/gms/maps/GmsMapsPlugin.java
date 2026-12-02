package ee.schimke.composeai.simulator.gms.maps;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SandboxContribution;
import ee.schimke.composeai.simulator.plugin.SimulatorCapability;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import ee.schimke.composeai.simulator.shadows.gms.ShadowCameraUpdateFactory;
import ee.schimke.composeai.simulator.shadows.gms.ShadowCircle;
import ee.schimke.composeai.simulator.shadows.gms.ShadowMapView;
import ee.schimke.composeai.simulator.shadows.gms.ShadowMapsInitializer;
import ee.schimke.composeai.simulator.shadows.gms.ShadowMarker;
import ee.schimke.composeai.simulator.shadows.gms.ShadowPolyline;
import java.util.Set;
import org.json.JSONObject;

/** Simulator plugin for Google Play services Maps. */
public final class GmsMapsPlugin implements SimulatorPlugin {

  private static final String SHADOW_PKG = "ee.schimke.composeai.simulator.shadows.gms.";
  private GmsMaps engine;

  @Override
  public String id() {
    return "gms-maps";
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return environment.supports(SimulatorCapability.GMS);
  }

  @Override
  public void configureSandbox(SandboxContribution sandbox, PluginEnvironment environment) {
    sandbox
        .addShadow(ShadowMapsInitializer.MAPS_INITIALIZER, SHADOW_PKG + "ShadowMapsInitializer")
        .addShadow(ShadowMapView.MAP_VIEW, SHADOW_PKG + "ShadowMapView")
        .addShadow(ShadowMarker.MARKER, SHADOW_PKG + "ShadowMarker")
        .addShadow(ShadowPolyline.POLYLINE, SHADOW_PKG + "ShadowPolyline")
        .addShadow(ShadowCircle.CIRCLE, SHADOW_PKG + "ShadowCircle")
        .addShadow(
            ShadowCameraUpdateFactory.CAMERA_UPDATE_FACTORY,
            SHADOW_PKG + "ShadowCameraUpdateFactory");
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    engine = GmsMaps.install(context.application());
    context.addControlPanel(new GmsMapsControls(engine));
  }

  @Override
  public Set<String> commandNames() {
    return Set.of("maps");
  }

  @Override
  public JSONObject handleCommand(String commandName, JSONObject payload) throws Exception {
    GmsMaps current = engine != null ? engine : GmsMaps.current();
    return current != null ? current.command(payload) : null;
  }
}
