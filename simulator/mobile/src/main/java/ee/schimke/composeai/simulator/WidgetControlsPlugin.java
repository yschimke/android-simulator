package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.PluginEnvironment;
import ee.schimke.composeai.simulator.plugin.PluginSessionContext;
import ee.schimke.composeai.simulator.plugin.SimulatorPlugin;
import java.util.HashSet;
import java.util.Set;

/**
 * The widgets control panel ({@code widgets}) of a phone with a home screen, for an app that has
 * widgets: add one, change its size and settings, update it, remove it.
 *
 * <p>What it offers follows the home screen, which the {@code widget} command, the picker, a drag
 * of a resize handle and a rotation change too, so each cycle (at most every {@link #CHECK_MILLIS})
 * this compares it with the panel and registers a new one when they differ.
 */
public final class WidgetControlsPlugin implements SimulatorPlugin {
  static final long CHECK_MILLIS = 250;

  private PluginSessionContext context;
  private WidgetControls.Choices choices;
  private WidgetControls panel;
  private Set<Integer> known;
  private long lastCheckNanos;

  @Override
  public String id() {
    return WidgetControlsSpec.ID;
  }

  @Override
  public boolean isEnabled(PluginEnvironment environment) {
    return "true".equals(environment.property(HomeScreen.PROPERTY))
        && !"wear".equalsIgnoreCase(
            environment.property("composeai.simulator.formFactor", "phone").trim());
  }

  @Override
  public void onSessionStart(PluginSessionContext context) {
    this.context = context;
    choices = new WidgetControls.Choices();
    panel = null;
    known = new HashSet<>();
    lastCheckNanos = 0;
  }

  @Override
  public void onCycle() {
    HomeScreen home = HomeScreen.current;
    // The home screen lays its grid out when it starts, after the session does.
    if (context == null || home == null || home.grid() == null) return;
    long now = System.nanoTime();
    if (lastCheckNanos != 0 && now - lastCheckNanos < CHECK_MILLIS * 1_000_000L) return;
    lastCheckNanos = now;
    select(home);
    WidgetControls next = new WidgetControls(home, choices);
    if (panel == null && home.widgets.providers().isEmpty()) return;
    if (panel != null && panel.signature.equals(next.signature)) return;
    // A change it had no room for may fit now.
    if (panel != null) choices.refused = null;
    panel = next;
    context.addControlPanel(panel);
  }

  /** Edits the widget placed last, and another once the one being edited is gone. */
  private void select(HomeScreen home) {
    Set<Integer> placed = new HashSet<>();
    int last = -1;
    for (WidgetHost.Hosted hosted : home.widgets.all()) {
      if (!hosted.placed) continue;
      placed.add(hosted.id);
      last = hosted.id;
      if (!known.contains(hosted.id)) choices.widgetId = hosted.id;
    }
    if (!placed.contains(choices.widgetId)) choices.widgetId = last;
    known = placed;
  }

  @Override
  public void onShutdown() {
    context = null;
    panel = null;
  }
}
