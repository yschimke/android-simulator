package ee.schimke.composeai.simulator;

import android.content.ComponentName;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * What a watch's system UI ({@code --launcher}) shows of the app beyond its activities, for the
 * {@code wear-watchface} and {@code wear-widgets} plugins' control panels: the tiles and Wear
 * Widgets carousel, and the watch face with its complication slots and style options.
 *
 * <p>Reads come from the system UI's own model; every change goes through the same control-channel
 * command a script would send ({@code tiles}, {@code watchface}), so the screen follows as it does
 * for that command. Call on the main thread, as control panels are.
 *
 * <p>By default a watch puts the app's Wear Widgets in its carousel and its complication data
 * sources on the watch face as the session starts ({@link #autoSurfaces()}), as a person would
 * after installing the app; {@code --no-auto-surfaces} leaves both empty.
 */
public final class WearSurfaces {

  /** {@code false} ({@code --no-auto-surfaces}): add nothing of the app's at launch. */
  public static final String AUTO_PROPERTY = "composeai.simulator.autoSurfaces";

  /**
   * Slots the built-in face offers: it has no slots of its own and draws each bound source's text
   * in a row, so a panel shows this many, or one more than are bound.
   */
  public static final int BUILT_IN_SLOTS = 3;

  private WearSurfaces() {}

  /** Whether the app's widgets and complication sources are added as the session starts. */
  public static boolean autoSurfaces() {
    return !"false".equalsIgnoreCase(System.getProperty(AUTO_PROPERTY, "true").trim());
  }

  /** Whether this session has a watch's system UI (a Wear app with {@code --launcher}). */
  public static boolean available() {
    return WearSystemUi.current != null;
  }

  private static WearSystemUi ui() {
    WearSystemUi ui = WearSystemUi.current;
    if (ui == null) throw new IllegalStateException("this session has no Wear system UI");
    return ui;
  }

  /**
   * A service's label from its manifest ({@code pkg/.Name}), or its class's simple name when it
   * has none of its own or cannot be read.
   */
  public static String label(String component) {
    ComponentName name = ComponentName.unflattenFromString(component);
    if (name == null) return component;
    String simple = name.getClassName().substring(name.getClassName().lastIndexOf('.') + 1);
    if (!available()) return simple;
    try {
      android.content.pm.PackageManager pm = ui().app().getPackageManager();
      android.content.pm.ServiceInfo info = pm.getServiceInfo(name, 0);
      if (info.labelRes == 0 && info.nonLocalizedLabel == null) return simple;
      CharSequence label = info.loadLabel(pm);
      return label == null || label.length() == 0 ? simple : label.toString();
    } catch (Exception e) {
      return simple;
    }
  }

  // ---------------------------------------------------------------------------------------------
  // The carousel

  /** A tile or Wear Widget the app offers, and whether it is in the carousel. */
  public static final class CarouselItem {
    /** The service, as {@code pkg/.Name}. */
    public final String component;

    /** {@code tile} or {@code widget}. */
    public final String kind;

    public final String label;
    public final boolean added;

    CarouselItem(String component, String kind, String label, boolean added) {
      this.component = component;
      this.kind = kind;
      this.label = label;
      this.added = added;
    }
  }

  /** Every tile and widget the app offers, widgets first, as its manifest declares them. */
  public static List<CarouselItem> carousel() {
    if (!available()) return Collections.emptyList();
    TileHost tiles = ui().tiles();
    List<CarouselItem> out = new ArrayList<>();
    for (TileHost.Item item : tiles.available()) {
      out.add(
          new CarouselItem(
              item.component.flattenToShortString(),
              item.kind,
              item.label,
              tiles.isAdded(item.key())));
    }
    return out;
  }

  /** The carousel's pages, in order: {@code widgets}, each tile's component, then {@code add}. */
  public static List<String> carouselPages() {
    return available() ? ui().tiles().pages() : Collections.emptyList();
  }

  /** Adds [component] to the carousel (and shows its page), or removes it. */
  public static void setInCarousel(String component, boolean add) throws JSONException {
    if (add) {
      ui().command("tiles", new JSONObject().put("op", "add").put("component", component));
    } else {
      ui().command("tiles", new JSONObject().put("op", "remove").put("component", component));
    }
  }

  /** How Wear Widgets are laid out in the carousel: {@code list}, {@code tiles} or {@code pages}. */
  public static String widgetLayout() {
    return available() ? ui().tiles().widgetLayout() : "list";
  }

  /**
   * Lays Wear Widgets out as one scrolling list ({@code list}), or a page each: in a tile's place
   * ({@code tiles}), or in their own small or large container ({@code pages}).
   */
  public static void setWidgetLayout(String layout) throws JSONException {
    ui().command("tiles", new JSONObject().put("op", "layout").put("value", layout));
  }

  /** Shows the carousel's first page. */
  public static void showCarousel() throws JSONException {
    ui().command("tiles", new JSONObject().put("op", "show").put("index", 0));
  }

  // ---------------------------------------------------------------------------------------------
  // The watch face

  /** One complication slot of the face showing, and the source bound to it. */
  public static final class Slot {
    public final int id;

    /** Wire {@code ComplicationType}s it takes; empty on the built-in face, which takes any. */
    public final int[] supportedTypes;

    public final boolean enabled;

    /** The bound source as {@code pkg/.Name}, or null. */
    public final String source;

    Slot(int id, int[] supportedTypes, boolean enabled, String source) {
      this.id = id;
      this.supportedTypes = supportedTypes;
      this.enabled = enabled;
      this.source = source;
    }
  }

  /** The watch faces the watch can show, by the name {@link #setWatchFace} takes. */
  public static List<String> watchFaces() {
    return available() ? ui().watchFaces().watchFaceTargets() : Collections.emptyList();
  }

  /** The face showing, as {@link #watchFaces} names it, or null for the built-in face. */
  public static String watchFace() {
    return available() ? ui().watchFaces().activeWatchFaceTarget() : null;
  }

  /** Shows [target], one of {@link #watchFaces}, or the built-in face for null. */
  public static void setWatchFace(String target) throws JSONException {
    if (target == null) {
      ui().command("watchface", new JSONObject().put("op", "unset"));
    } else {
      ui().command("watchface", new JSONObject().put("op", "set").put("component", target));
    }
  }

  /** Every complication data source on the watch: the app's, and its other apps'. */
  public static List<String> complicationSources() {
    if (!available()) return Collections.emptyList();
    List<String> out = new ArrayList<>();
    for (ComponentName c : ui().watchFaces().complicationSources()) {
      out.add(c.flattenToShortString());
    }
    return out;
  }

  /**
   * The face's complication slots, each with its source: the app's face's own, or {@link
   * #BUILT_IN_SLOTS} (more when more are bound) for the built-in face.
   */
  public static List<Slot> slots() {
    if (!available()) return Collections.emptyList();
    WatchFaceHost host = ui().watchFaces();
    List<Slot> out = new ArrayList<>();
    if (host.hosting()) {
      for (WatchFaceClient.Slot slot : host.slots()) {
        ComponentName source = host.sourceAt(slot.id);
        out.add(
            new Slot(
                slot.id,
                slot.supportedTypes.clone(),
                slot.enabled,
                source == null ? null : source.flattenToShortString()));
      }
      return out;
    }
    int count = BUILT_IN_SLOTS;
    while (host.sourceAt(count - 1) != null) count++;
    for (int id = 0; id < count; id++) {
      ComponentName source = host.sourceAt(id);
      out.add(new Slot(id, new int[0], true, source == null ? null : source.flattenToShortString()));
    }
    return out;
  }

  /**
   * Binds [source] (one of {@link #complicationSources}) to slot [id] of the face showing, as the
   * type the slot and source both take, best first; or empties the slot when [source] is null.
   */
  public static void setComplication(int id, String source) throws JSONException {
    WatchFaceHost host = ui().watchFaces();
    if (source == null) {
      ui().command("watchface", new JSONObject().put("op", "uncomplication").put("slot", id));
      return;
    }
    ComponentName component = ComponentName.unflattenFromString(source);
    if (component == null) throw new IllegalArgumentException("not a component: " + source);
    WatchFaceClient.Slot slot = null;
    if (host.hosting()) {
      for (WatchFaceClient.Slot s : host.slots()) if (s.id == id) slot = s;
    }
    int type = WatchFaceHost.preferredType(host.supportedTypes(component), slot);
    if (type < 0) {
      throw new IllegalArgumentException(
          "slot " + id + " takes none of the types " + source + " supplies");
    }
    ui().command(
            "watchface",
            new JSONObject()
                .put("op", "complication")
                .put("component", source)
                .put("slot", id)
                .put("type", type));
  }

  /**
   * The face's style settings, as {@code watchface op:status} reports them under {@code
   * configurations}: {@code [{id, kind, displayName, value, options:[{id, displayName}]}]}.
   */
  public static JSONArray configurations() {
    return available() ? ui().watchFaces().configurations() : new JSONArray();
  }

  /** The face's flavors, {@code {active, flavors:[{id, displayName}]}}, or null. */
  public static JSONObject flavors() throws JSONException {
    return available() ? ui().watchFaces().flavors() : null;
  }

  /** Sets style setting [id] to option [value] (an option's id, or true / false). */
  public static void setConfiguration(String id, String value) throws JSONException {
    ui().command(
            "watchface",
            new JSONObject().put("op", "config").put("configId", id).put("value", value));
  }

  /** Applies flavor [id]. */
  public static void setFlavor(String id) throws JSONException {
    ui().command("watchface", new JSONObject().put("op", "config").put("flavor", id));
  }

  /** Shows the watch face. */
  public static void showWatchFace() throws JSONException {
    ui().command("home", new JSONObject());
  }
}
