package ee.schimke.composeai.simulator.wear.surfaces;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class ControlsSpecTest {

  @Test
  public void widgetsPanelHasASwitchPerItemGroupedByKind() {
    ControlPanelSpec spec =
        WearWidgetsControlsSpec.spec(
            Arrays.asList(
                new WearWidgetsControlsSpec.Item("Media", "widget"),
                new WearWidgetsControlsSpec.Item("Media", "tile"),
                new WearWidgetsControlsSpec.Item("Media", "widget")));
    assertEquals("wear-widgets", spec.id);
    ControlSpec widget = spec.control("item0");
    ControlSpec tile = spec.control("item1");
    assertEquals(ControlSpec.Type.TOGGLE, widget.type());
    assertEquals("Widgets", widget.group());
    assertEquals("Tiles", tile.group());
    // A tile and a widget with the app's label are told apart by their group; two widgets with
    // one label by a number.
    assertEquals("Media", widget.label());
    assertEquals("Media", tile.label());
    assertEquals("Media (2)", spec.control("item2").label());
    assertTrue(spec.control(WearWidgetsControlsSpec.CAROUSEL).isReadOnly());
    assertEquals(ControlSpec.Type.ACTION, spec.control(WearWidgetsControlsSpec.SHOW).type());
    ControlSpec layout = spec.control(WearWidgetsControlsSpec.LAYOUT);
    assertEquals(ControlSpec.Type.CHOICE, layout.type());
    assertEquals("tiles", layout.coerce("tiles"));
    assertEquals("pages", layout.coerce("pages"));
  }

  @Test
  public void anAppWithOnlyTilesHasNoWidgetLayout() {
    ControlPanelSpec spec =
        WearWidgetsControlsSpec.spec(
            Arrays.asList(new WearWidgetsControlsSpec.Item("Media", "tile")));
    assertEquals(null, spec.control(WearWidgetsControlsSpec.LAYOUT));
  }

  @Test
  public void carouselLineCountsWidgetsAndTiles() {
    assertEquals("empty", WearWidgetsControlsSpec.carouselLine(0, 0));
    assertEquals("1 widget", WearWidgetsControlsSpec.carouselLine(1, 0));
    assertEquals("2 widgets, 1 tile", WearWidgetsControlsSpec.carouselLine(2, 1));
  }

  @Test
  public void watchFacePanelOffersFacesSlotsSourcesAndStyles() {
    WearWatchFaceControlsSpec.Model model =
        new WearWatchFaceControlsSpec.Model(
            Collections.singletonList("Analog"),
            Arrays.asList("Slot 100", "Slot 101"),
            Arrays.asList("Media", "Steps"),
            Arrays.asList("Day", "Night"),
            Arrays.asList(
                new WearWatchFaceControlsSpec.Style(
                    "Color", false, Arrays.asList("Red", "Blue")),
                new WearWatchFaceControlsSpec.Style("Ticks", true, Collections.emptyList())));
    ControlPanelSpec spec = WearWatchFaceControlsSpec.spec(model);
    assertEquals("wear-watchface", spec.id);
    // Offered on every watch, before the app sets a face or fills a slot.
    assertTrue(spec.featured);
    assertEquals(
        Arrays.asList("Built-in", "Analog"),
        spec.control(WearWatchFaceControlsSpec.FACE).options());
    ControlSpec slot = spec.control("slot1");
    assertEquals("Slot 101", slot.label());
    assertEquals(Arrays.asList("None", "Media", "Steps"), slot.options());
    assertEquals("Complications", slot.group());
    assertEquals(Arrays.asList("Day", "Night"), spec.control("flavor").options());
    assertEquals(Arrays.asList("Red", "Blue"), spec.control("style0").options());
    assertEquals(ControlSpec.Type.TOGGLE, spec.control("style1").type());
    assertNotNull(spec.control(WearWatchFaceControlsSpec.SUMMARY));
    assertNotNull(spec.control(WearWatchFaceControlsSpec.SHOW));
  }

  @Test
  public void aFaceWithoutFlavorsHasNoFlavorChoice() {
    ControlPanelSpec spec =
        WearWatchFaceControlsSpec.spec(
            new WearWatchFaceControlsSpec.Model(
                Collections.emptyList(),
                Collections.singletonList("Complication 1"),
                Collections.emptyList(),
                Collections.emptyList(),
                Collections.emptyList()));
    assertEquals(null, spec.control("flavor"));
    assertEquals(Collections.singletonList("None"), spec.control("slot0").options());
  }

  @Test
  public void labelsAreClippedAndMadeUnique() {
    List<String> out = Labels.distinct(Arrays.asList("A", "A", " ", "A"));
    assertEquals(Arrays.asList("A", "A (2)", "?", "A (3)"), out);
    String longLabel = new String(new char[100]).replace('\0', 'x');
    assertEquals(Labels.MAX, Labels.distinct(Collections.singletonList(longLabel)).get(0).length());
    assertEquals("Source", Labels.simpleName("com.example/.data.Source"));
  }
}
