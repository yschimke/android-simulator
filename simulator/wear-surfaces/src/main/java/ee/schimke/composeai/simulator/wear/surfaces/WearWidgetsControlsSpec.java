package ee.schimke.composeai.simulator.wear.surfaces;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.ArrayList;
import java.util.List;

/**
 * The tiles and widgets panel's controls: a switch per tile and Wear Widget the app offers, on when
 * it is in the watch's carousel, how widgets are laid out (when the app has any), a line saying
 * what the carousel holds, and a button that shows it.
 * The switches are the app's own, so the panel is built per session from what its manifest
 * declares. No Android here: the panel previews describe it from this.
 */
public final class WearWidgetsControlsSpec {
  public static final String ID = "wear-widgets";
  public static final String TITLE = "Tiles & widgets";
  public static final int ORDER = 26;

  /** The carousel line's key, and the show button's. */
  public static final String CAROUSEL = "carousel";

  public static final String SHOW = "show";

  /**
   * How widgets are laid out: {@code list}, one scrolling page as Samsung's watches show them;
   * {@code tiles}, a carousel page each as Wear OS shows widgets in tiles' place; or {@code pages},
   * a page each in the widget's own container, as Wear OS 7 shows them.
   */
  public static final String LAYOUT = "layout";

  public static final String LAYOUT_LIST = "list";
  public static final String LAYOUT_TILES = "tiles";
  public static final String LAYOUT_PAGES = "pages";

  /** One tile or widget, as the app's manifest labels it. */
  public static final class Item {
    public final String label;

    /** {@code tile} or {@code widget}. */
    public final String kind;

    public Item(String label, String kind) {
      this.label = label;
      this.kind = kind;
    }

    boolean tile() {
      return "tile".equals(kind);
    }
  }

  private WearWidgetsControlsSpec() {}

  /** The switch for the [index]th item. */
  public static String key(int index) {
    return "item" + index;
  }

  public static ControlPanelSpec spec(List<Item> items) {
    // Unique within each group: a tile and a widget often share the app's label.
    List<String> widgetLabels = new ArrayList<>();
    List<String> tileLabels = new ArrayList<>();
    for (Item item : items) (item.tile() ? tileLabels : widgetLabels).add(item.label);
    widgetLabels = Labels.distinct(widgetLabels);
    tileLabels = Labels.distinct(tileLabels);
    List<ControlSpec> controls = new ArrayList<>();
    int widgets = 0;
    int tiles = 0;
    for (int i = 0; i < items.size(); i++) {
      boolean tile = items.get(i).tile();
      String label = tile ? tileLabels.get(tiles++) : widgetLabels.get(widgets++);
      controls.add(ControlSpec.toggle(key(i), label).inGroup(tile ? "Tiles" : "Widgets"));
    }
    if (widgets > 0) {
      controls.add(
          ControlSpec.choice(LAYOUT, "Widgets as", LAYOUT_LIST, LAYOUT_TILES, LAYOUT_PAGES));
    }
    controls.add(ControlSpec.status(CAROUSEL, "Carousel"));
    controls.add(ControlSpec.action(SHOW, "Show carousel"));
    return new ControlPanelSpec(ID, TITLE, ORDER, controls);
  }

  /** What the carousel holds, as its line reads: {@code 2 widgets, 1 tile}. */
  public static String carouselLine(int widgets, int tiles) {
    if (widgets == 0 && tiles == 0) return "empty";
    List<String> parts = new ArrayList<>();
    if (widgets > 0) parts.add(widgets + (widgets == 1 ? " widget" : " widgets"));
    if (tiles > 0) parts.add(tiles + (tiles == 1 ? " tile" : " tiles"));
    return String.join(", ", parts);
  }
}
