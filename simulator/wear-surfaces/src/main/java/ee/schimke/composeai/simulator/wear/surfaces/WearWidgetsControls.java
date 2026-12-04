package ee.schimke.composeai.simulator.wear.surfaces;

import ee.schimke.composeai.simulator.WearSurfaces;
import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.List;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * The tiles and widgets panel: a switch per tile and Wear Widget the app offers, which adds it to
 * the watch's carousel ({@code tiles op:add}, showing its page) or removes it. In use while
 * anything of the app's is in the carousel, which by default its widgets are from the start.
 */
final class WearWidgetsControls implements ControlPanel {
  /** The items' components, by switch index. */
  private final List<String> components = new ArrayList<>();

  private final ControlPanelSpec spec;

  WearWidgetsControls(List<WearSurfaces.CarouselItem> items) {
    List<WearWidgetsControlsSpec.Item> labels = new ArrayList<>();
    for (WearSurfaces.CarouselItem item : items) {
      components.add(item.component);
      labels.add(new WearWidgetsControlsSpec.Item(item.label, item.kind));
    }
    this.spec = WearWidgetsControlsSpec.spec(labels);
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
  public List<ControlSpec> controls() {
    return spec.controls;
  }

  @Override
  public JSONObject values() {
    JSONObject out = new JSONObject();
    try {
      int widgets = 0;
      int tiles = 0;
      for (WearSurfaces.CarouselItem item : WearSurfaces.carousel()) {
        int index = components.indexOf(item.component);
        if (index >= 0) out.put(WearWidgetsControlsSpec.key(index), item.added);
        if (!item.added) continue;
        if ("tile".equals(item.kind)) tiles++;
        else widgets++;
      }
      out.put(WearWidgetsControlsSpec.LAYOUT, WearSurfaces.widgetLayout());
      out.put(WearWidgetsControlsSpec.CAROUSEL, WearWidgetsControlsSpec.carouselLine(widgets, tiles));
    } catch (JSONException | RuntimeException e) {
      // The system UI is going away with the session: nothing to report.
    }
    return out;
  }

  @Override
  public boolean isActive() {
    for (WearSurfaces.CarouselItem item : WearSurfaces.carousel()) if (item.added) return true;
    return false;
  }

  @Override
  public void setValues(JSONObject values) throws Exception {
    List<WearSurfaces.CarouselItem> now = WearSurfaces.carousel();
    Iterator<String> keys = values.keys();
    while (keys.hasNext()) {
      String key = keys.next();
      if (key.equals(WearWidgetsControlsSpec.SHOW)) {
        WearSurfaces.showCarousel();
        continue;
      }
      if (key.equals(WearWidgetsControlsSpec.LAYOUT)) {
        WearSurfaces.setWidgetLayout(values.getString(key));
        continue;
      }
      int index = components.indexOf(component(key));
      if (index < 0) continue;
      String component = components.get(index);
      boolean want = values.getBoolean(key);
      boolean added = false;
      for (WearSurfaces.CarouselItem item : now) {
        if (item.component.equals(component)) added = item.added;
      }
      if (want != added) WearSurfaces.setInCarousel(component, want);
    }
  }

  /** The component switch [key] stands for, or null. */
  private String component(String key) {
    for (int i = 0; i < components.size(); i++) {
      if (WearWidgetsControlsSpec.key(i).equals(key)) return components.get(i);
    }
    return null;
  }
}
