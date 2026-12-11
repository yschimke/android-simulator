package ee.schimke.composeai.simulator.wear.surfaces;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * The watch face panel's controls: which face the watch shows, the complication data source on
 * each of its slots, and its style options (flavors, and each user style setting). The slots and
 * options are the face's own, so the panel is rebuilt as the face changes. No Android here: the
 * panel previews describe it from this.
 */
public final class WearWatchFaceControlsSpec {
  public static final String ID = "wear-watchface";
  public static final String TITLE = "Watch face";
  public static final int ORDER = 24;

  public static final String FACE = "face";
  public static final String FLAVOR = "flavor";
  public static final String SUMMARY = "summary";
  public static final String SHOW = "show";

  /** The face option for the watch's own, and the slot option for no complication. */
  public static final String BUILT_IN = "Built-in";

  public static final String NONE = "None";

  /** A style setting: a switch, or a choice of its options' names. */
  public static final class Style {
    public final String label;
    public final boolean toggle;
    public final List<String> options;

    public Style(String label, boolean toggle, List<String> options) {
      this.label = label;
      this.toggle = toggle;
      this.options = Collections.unmodifiableList(new ArrayList<>(options));
    }
  }

  /** What the panel offers, by label. */
  public static final class Model {
    /** The faces besides the built-in one. */
    public final List<String> faces;

    /** Each slot's label, and the sources any of them can take. */
    public final List<String> slots;

    public final List<String> sources;

    /** The face's flavors, or empty. */
    public final List<String> flavors;

    public final List<Style> styles;

    public Model(
        List<String> faces,
        List<String> slots,
        List<String> sources,
        List<String> flavors,
        List<Style> styles) {
      this.faces = Labels.distinct(faces);
      this.slots = Collections.unmodifiableList(new ArrayList<>(slots));
      this.sources = Labels.distinct(sources);
      this.flavors = Labels.distinct(flavors);
      this.styles = Collections.unmodifiableList(new ArrayList<>(styles));
    }

    /** The face choice's options: the built-in face, then the others. */
    public List<String> faceOptions() {
      List<String> out = new ArrayList<>();
      out.add(BUILT_IN);
      out.addAll(faces);
      return Labels.distinct(out);
    }

    /** A slot choice's options: none, then each source. */
    public List<String> sourceOptions() {
      List<String> out = new ArrayList<>();
      out.add(NONE);
      out.addAll(sources);
      return Labels.distinct(out);
    }

    /** A style choice's options, as the panel shows them. */
    public List<String> styleOptions(int index) {
      return Labels.distinct(styles.get(index).options);
    }
  }

  private WearWatchFaceControlsSpec() {}

  public static String slotKey(int index) {
    return "slot" + index;
  }

  public static String styleKey(int index) {
    return "style" + index;
  }

  public static ControlPanelSpec spec(Model model) {
    List<ControlSpec> controls = new ArrayList<>();
    controls.add(choice(FACE, "Watch face", model.faceOptions()));
    controls.add(ControlSpec.status(SUMMARY, "Showing"));
    List<String> sources = model.sourceOptions();
    for (int i = 0; i < model.slots.size(); i++) {
      controls.add(choice(slotKey(i), model.slots.get(i), sources).inGroup("Complications"));
    }
    if (!model.flavors.isEmpty()) {
      controls.add(choice(FLAVOR, "Flavor", model.flavors).inGroup("Options"));
    }
    for (int i = 0; i < model.styles.size(); i++) {
      Style style = model.styles.get(i);
      String label = Labels.clip(style.label);
      controls.add(
          (style.toggle
                  ? ControlSpec.toggle(styleKey(i), label)
                  : choice(styleKey(i), label, model.styleOptions(i)))
              .inGroup("Options"));
    }
    controls.add(ControlSpec.action(SHOW, "Show watch face"));
    // Featured: which face a watch shows, and its slots, are worth setting on any watch app.
    return new ControlPanelSpec(ID, TITLE, ORDER, controls, /* featured= */ true);
  }

  private static ControlSpec choice(String key, String label, List<String> options) {
    return ControlSpec.choice(key, label, options.toArray(new String[0]));
  }
}
