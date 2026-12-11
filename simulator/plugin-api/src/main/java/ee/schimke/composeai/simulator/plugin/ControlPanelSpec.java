package ee.schimke.composeai.simulator.plugin;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/**
 * What a {@link ControlPanel} offers, apart from the state it binds: its id, title, order and
 * controls. Keep a panel's spec in a class of its own with no Android in it, as the built-in
 * panels and plugins do, so tools that never run a simulator (the panel previews, documentation)
 * can describe the panel.
 */
public final class ControlPanelSpec {
  public final String id;
  public final String title;
  public final int order;
  public final List<ControlSpec> controls;

  /** Whether hosts offer the panel by default: see {@link ControlPanel#isFeatured()}. */
  public final boolean featured;

  public ControlPanelSpec(String id, String title, int order, List<ControlSpec> controls) {
    this(id, title, order, controls, false);
  }

  public ControlPanelSpec(
      String id, String title, int order, List<ControlSpec> controls, boolean featured) {
    this.id = Objects.requireNonNull(id, "id");
    this.title = Objects.requireNonNull(title, "title");
    this.order = order;
    this.controls = Collections.unmodifiableList(new ArrayList<>(controls));
    this.featured = featured;
  }

  /** The control keyed {@code key}, or {@code null}. */
  public ControlSpec control(String key) {
    for (ControlSpec spec : controls) {
      if (spec.key().equals(key)) return spec;
    }
    return null;
  }
}
