package ee.schimke.composeai.simulator;

import android.appwidget.AppWidgetProviderInfo;
import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The widgets panel over the home screen as it stands: what the {@code widget} command does, for a
 * person. {@link WidgetControlsPlugin} registers a new one when what it offers changes. In use while
 * the home screen has a widget.
 */
final class WidgetControls implements ControlPanel {

  /** What a person chose, kept as the panel is rebuilt around it. */
  static final class Choices {
    /** Index into {@link WidgetHost#pickable}. */
    int provider;

    /** The placed widget being edited, or -1. */
    int widgetId = -1;

    /** Why the last change was refused, until one is not; null when it was not. */
    String refused;
  }

  private static final String GONE = "That widget is no longer on the home screen";

  private final HomeScreen home;
  private final Choices choices;
  private final List<AppWidgetProviderInfo> providers;
  private final List<String> providerLabels;
  private final List<Integer> placedIds = new ArrayList<>();
  private final List<String> placedLabels;
  private final ControlPanelSpec spec;

  /** What the panel offers: a new panel is due when this differs from the registered one's. */
  final String signature;

  WidgetControls(HomeScreen home, Choices choices) {
    this.home = home;
    this.choices = choices;
    this.providers = home.widgets.pickable();
    List<String> labels = new ArrayList<>();
    for (AppWidgetProviderInfo info : providers) labels.add(home.widgets.label(info));
    this.providerLabels = WidgetControlsSpec.distinct(labels);
    List<String> placed = new ArrayList<>();
    WidgetHost.Hosted selected = null;
    for (WidgetHost.Hosted hosted : home.widgets.all()) {
      if (!hosted.placed) continue;
      placedIds.add(hosted.id);
      placed.add(home.widgets.label(hosted.info));
      if (hosted.id == choices.widgetId) selected = hosted;
    }
    this.placedLabels = WidgetControlsSpec.distinct(placed);
    WidgetControlsSpec.Selected edited = selected == null ? null : edited(selected);
    this.spec = WidgetControlsSpec.spec(providerLabels, placedLabels, edited);
    StringBuilder signature = new StringBuilder(placedIds.toString());
    for (ControlSpec control : spec.controls) signature.append(control.toJson());
    this.signature = signature.toString();
  }

  private WidgetControlsSpec.Selected edited(WidgetHost.Hosted hosted) {
    int[] min = home.widgets.minSpan(hosted.info);
    int[] max = home.widgets.maxSpan(hosted.info);
    LauncherGrid grid = home.grid();
    return new WidgetControlsSpec.Selected(
        min[0],
        Math.max(min[0], Math.min(max[0], grid.columns)),
        min[1],
        Math.max(min[1], Math.min(max[1], grid.rows)),
        WidgetHost.reconfigurable(hosted.info));
  }

  @Override
  public String id() {
    return spec.id;
  }

  @Override
  public String title() {
    return spec.title;
  }

  @Override
  public int order() {
    return spec.order;
  }

  @Override
  public boolean isFeatured() {
    return spec.featured;
  }

  @Override
  public List<ControlSpec> controls() {
    return spec.controls;
  }

  @Override
  public JSONObject values() {
    JSONObject out = new JSONObject();
    int placed = 0;
    int configuring = 0;
    for (WidgetHost.Hosted hosted : home.widgets.all()) {
      if (hosted.placed) placed++;
      else configuring++;
    }
    try {
      out.put(
          WidgetControlsSpec.SUMMARY,
          choices.refused != null
              ? choices.refused
              : WidgetControlsSpec.summary(placed, configuring));
      if (choices.provider < providers.size()) {
        AppWidgetProviderInfo info = providers.get(choices.provider);
        int[] span = home.widgets.defaultSpan(info);
        out.put(WidgetControlsSpec.PROVIDER, providerLabels.get(choices.provider));
        out.put(
            WidgetControlsSpec.ABOUT,
            WidgetControlsSpec.about(
                span[0],
                span[1],
                WidgetHost.configuresOnAdd(info),
                home.widgets.description(info)));
      }
      int index = placedIds.indexOf(choices.widgetId);
      WidgetHost.Hosted selected = home.widgets.get(choices.widgetId);
      if (index >= 0 && selected != null) {
        out.put(WidgetControlsSpec.PLACED, placedLabels.get(index));
        if (spec.control(WidgetControlsSpec.WIDTH) != null) {
          out.put(WidgetControlsSpec.WIDTH, selected.spanX);
        }
        if (spec.control(WidgetControlsSpec.HEIGHT) != null) {
          out.put(WidgetControlsSpec.HEIGHT, selected.spanY);
        }
      }
    } catch (JSONException e) {
      throw new IllegalStateException(e);
    }
    return out;
  }

  @Override
  public boolean isActive() {
    for (WidgetHost.Hosted hosted : home.widgets.all()) if (hosted.placed) return true;
    return false;
  }

  @Override
  public void setValues(JSONObject values) throws Exception {
    // Said in the panel rather than thrown: a full home screen is no error of the app's, which is
    // how the session reports a command that throws.
    String refused = apply(values);
    choices.refused = refused == null ? null : WidgetControlsSpec.clip(refused);
  }

  /** Makes the change, or answers why there is no making it. */
  private String apply(JSONObject values) throws JSONException {
    // The choices first: what else is sent with them is for the widget they name.
    if (values.has(WidgetControlsSpec.PROVIDER)) {
      choices.provider =
          providerLabels.indexOf(values.getString(WidgetControlsSpec.PROVIDER));
    }
    if (values.has(WidgetControlsSpec.PLACED)) {
      choices.widgetId =
          placedIds.get(placedLabels.indexOf(values.getString(WidgetControlsSpec.PLACED)));
    }
    if (values.has(WidgetControlsSpec.WIDTH) || values.has(WidgetControlsSpec.HEIGHT)) {
      WidgetHost.Hosted hosted = home.widgets.get(choices.widgetId);
      if (hosted == null) return GONE;
      int spanX = values.optInt(WidgetControlsSpec.WIDTH, hosted.spanX);
      int spanY = values.optInt(WidgetControlsSpec.HEIGHT, hosted.spanY);
      home.showHome();
      if (!home.widgets.resizeMoving(hosted, spanX, spanY)) {
        return "No room for it at " + spanX + "×" + spanY + ": remove or shrink another";
      }
    }
    if (values.optBoolean(WidgetControlsSpec.ADD)) {
      AppWidgetProviderInfo info = providers.get(choices.provider);
      home.showHome();
      int[] span = home.widgets.defaultSpan(info);
      if (home.findCell(span[0], span[1], null, null, -1) == null) {
        return "No room for " + home.widgets.label(info) + ": remove or shrink a widget";
      }
      home.widgets.add(info, null, null, null, null, false);
    }
    boolean configure = values.optBoolean(WidgetControlsSpec.CONFIGURE);
    boolean update = values.optBoolean(WidgetControlsSpec.UPDATE);
    boolean remove = values.optBoolean(WidgetControlsSpec.REMOVE);
    if (configure || update || remove) {
      WidgetHost.Hosted hosted = home.widgets.get(choices.widgetId);
      if (hosted == null) return GONE;
      if (configure) home.widgets.reconfigure(hosted);
      if (update) home.widgets.update(hosted);
      if (remove) home.widgets.remove(hosted);
    }
    if (values.optBoolean(WidgetControlsSpec.PICKER)) {
      home.goHome();
      home.setOverlay("picker");
    }
    if (values.optBoolean(WidgetControlsSpec.HOME)) home.goHome();
    return null;
  }
}
