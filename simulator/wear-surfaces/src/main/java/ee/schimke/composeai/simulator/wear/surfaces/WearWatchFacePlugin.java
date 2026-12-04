package ee.schimke.composeai.simulator.wear.surfaces;

import ee.schimke.composeai.simulator.WearSurfaces;
import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;

/**
 * The watch face's control panel ({@code wear-watchface}) on a watch with its system UI: the face
 * shown, the complication data source on each slot, and the face's flavors and style options.
 *
 * <p>A face's slots and options are its own, and an androidx face reports them only once it has
 * started, so each cycle (at most every {@link #CHECK_MILLIS}) this compares what the panel offers
 * with the face as it stands, and registers a new panel when they differ.
 */
public final class WearWatchFacePlugin implements SimulatorPlugin {
  static final long CHECK_MILLIS = 500;
  private static final String FORM_FACTOR = "composeai.simulator.formFactor";

  private PluginSessionContext context;
  private WearWatchFaceControls panel;
  private long lastCheckNanos;

  @Override
  public String id() {
    return WearWatchFaceControlsSpec.ID;
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return isWatch(environment);
  }

  static boolean isWatch(PluginEnvironment environment) {
    return "wear".equalsIgnoreCase(environment.property(FORM_FACTOR, "phone").trim());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    if (!WearSurfaces.available()) return;
    this.context = context;
    refresh();
  }

  @Override
  public void onCycle() {
    if (context == null) return;
    long now = System.nanoTime();
    if (lastCheckNanos != 0 && now - lastCheckNanos < CHECK_MILLIS * 1_000_000L) return;
    lastCheckNanos = now;
    refresh();
  }

  private void refresh() {
    WatchFaceSnapshot snapshot;
    try {
      snapshot = new WatchFaceSnapshot();
    } catch (Exception e) {
      return;
    }
    if (panel != null && panel.snapshot.signature.equals(snapshot.signature)) return;
    panel = new WearWatchFaceControls(snapshot);
    context.addControlPanel(panel);
  }

  @Override
  public void onShutdown() {
    context = null;
    panel = null;
  }
}
