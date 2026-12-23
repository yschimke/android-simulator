package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/**
 * The phone's widgets panel: the app's widgets to choose from and an Add button, then, once the
 * home screen has some, the one being edited with its size in cells, its settings, an update and a
 * Remove button. The choices are the app's own, so the panel is built per session from what its
 * manifest declares and what is placed. No Android here: the panel previews describe it from this.
 */
public final class WidgetControlsSpec {
  public static final String ID = "widgets";
  public static final String TITLE = "Widgets";
  public static final int ORDER = 22;

  /** What the home screen holds, or why the last change was refused. */
  public static final String SUMMARY = "summary";

  public static final String PROVIDER = "provider";
  public static final String ABOUT = "about";
  public static final String ADD = "add";
  public static final String PICKER = "picker";
  public static final String HOME = "home";

  /** The placed widget the controls after it change. */
  public static final String PLACED = "placed";

  public static final String WIDTH = "width";
  public static final String HEIGHT = "height";
  public static final String CONFIGURE = "configure";
  public static final String UPDATE = "update";
  public static final String REMOVE = "remove";

  /** How long an option or a status line may be before it is clipped. */
  static final int MAX_LABEL = 60;

  /** The placed widget being edited: the spans it takes, and whether its settings reopen. */
  public static final class Selected {
    final int minX;
    final int maxX;
    final int minY;
    final int maxY;
    final boolean configurable;

    public Selected(int minX, int maxX, int minY, int maxY, boolean configurable) {
      this.minX = minX;
      this.maxX = maxX;
      this.minY = minY;
      this.maxY = maxY;
      this.configurable = configurable;
    }
  }

  private WidgetControlsSpec() {}

  /**
   * The panel for an app whose picker offers [providers], with [placed] on the home screen (both
   * {@link #distinct} labels) and [selected] being edited, null when nothing is placed.
   */
  public static ControlPanelSpec spec(
      List<String> providers, List<String> placed, Selected selected) {
    List<ControlSpec> controls = new ArrayList<>();
    controls.add(ControlSpec.status(SUMMARY, "Home screen"));
    String adding = "Add a widget";
    if (!providers.isEmpty()) {
      controls.add(
          ControlSpec.choice(PROVIDER, "Widget to add", providers.toArray(new String[0]))
              .inGroup(adding));
      controls.add(ControlSpec.status(ABOUT, "About").inGroup(adding));
      controls.add(ControlSpec.action(ADD, "Add").inGroup(adding));
      controls.add(ControlSpec.action(PICKER, "Picker").inGroup(adding));
    }
    controls.add(ControlSpec.action(HOME, "Show home").inGroup(adding));
    if (!placed.isEmpty() && selected != null) {
      String editing = "On the home screen";
      controls.add(
          ControlSpec.choice(PLACED, "Widget to change", placed.toArray(new String[0]))
              .inGroup(editing));
      if (selected.maxX > selected.minX) {
        controls.add(
            ControlSpec.integer(WIDTH, "Width", selected.minX, selected.maxX)
                .withUnit("cells")
                .inGroup(editing));
      }
      if (selected.maxY > selected.minY) {
        controls.add(
            ControlSpec.integer(HEIGHT, "Height", selected.minY, selected.maxY)
                .withUnit("cells")
                .inGroup(editing));
      }
      if (selected.configurable) {
        controls.add(ControlSpec.action(CONFIGURE, "Configure").inGroup(editing));
      }
      controls.add(ControlSpec.action(UPDATE, "Update").inGroup(editing));
      controls.add(ControlSpec.action(REMOVE, "Remove").inGroup(editing));
    }
    return new ControlPanelSpec(ID, TITLE, ORDER, controls, true);
  }

  /** What the home screen holds, as its line reads: {@code 2 widgets, 1 being set up}. */
  public static String summary(int placed, int configuring) {
    String line = placed == 0 ? "No widgets" : placed == 1 ? "1 widget" : placed + " widgets";
    return configuring == 0 ? line : line + ", " + configuring + " being set up";
  }

  /** A provider's line: {@code 4×2, set up when added: Your tasks for today}. */
  public static String about(int spanX, int spanY, boolean setUp, String description) {
    String line = spanX + "×" + spanY + (setUp ? ", set up when added" : "");
    return clip(
        description == null || description.trim().isEmpty()
            ? line
            : line + ": " + description.trim());
  }

  /** [labels], each clipped and told apart by a " (2)", " (3)" … suffix, in order. */
  public static List<String> distinct(List<String> labels) {
    List<String> out = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (String label : labels) {
      String base = clip(label == null || label.trim().isEmpty() ? "?" : label.trim());
      String unique = base;
      for (int n = 2; !seen.add(unique); n++) unique = base + " (" + n + ")";
      out.add(unique);
    }
    return Collections.unmodifiableList(out);
  }

  static String clip(String line) {
    return line.length() <= MAX_LABEL ? line : line.substring(0, MAX_LABEL - 1) + "…";
  }
}
