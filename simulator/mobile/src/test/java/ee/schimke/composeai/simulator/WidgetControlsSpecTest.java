package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import org.junit.Test;

public class WidgetControlsSpecTest {
  private static final List<String> PROVIDERS = Arrays.asList("Today", "Task list");

  @Test
  public void anEmptyHomeScreenOnlyOffersToAdd() {
    ControlPanelSpec spec = WidgetControlsSpec.spec(PROVIDERS, Collections.emptyList(), null);
    assertEquals("widgets", spec.id);
    assertTrue(spec.featured);
    assertEquals(PROVIDERS, spec.control(WidgetControlsSpec.PROVIDER).options());
    assertEquals(ControlSpec.Type.ACTION, spec.control(WidgetControlsSpec.ADD).type());
    assertNull(spec.control(WidgetControlsSpec.PLACED));
    assertNull(spec.control(WidgetControlsSpec.REMOVE));
  }

  @Test
  public void aPlacedWidgetIsSizedWithinItsSpans() {
    ControlPanelSpec spec =
        WidgetControlsSpec.spec(
            PROVIDERS,
            Collections.singletonList("Today"),
            new WidgetControlsSpec.Selected(2, 4, 1, 1, false));
    assertEquals(3L, spec.control(WidgetControlsSpec.WIDTH).coerce(3));
    assertEquals(2, (int) spec.control(WidgetControlsSpec.WIDTH).min());
    assertEquals(4, (int) spec.control(WidgetControlsSpec.WIDTH).max());
    // It does not resize vertically, and has no settings to reopen.
    assertNull(spec.control(WidgetControlsSpec.HEIGHT));
    assertNull(spec.control(WidgetControlsSpec.CONFIGURE));
    assertNotNull(spec.control(WidgetControlsSpec.REMOVE));
  }

  @Test
  public void aHiddenProvidersPinnedWidgetCanStillBeChanged() {
    ControlPanelSpec spec =
        WidgetControlsSpec.spec(
            Collections.emptyList(),
            Collections.singletonList("Pinned"),
            new WidgetControlsSpec.Selected(1, 1, 1, 1, true));
    assertNull(spec.control(WidgetControlsSpec.PROVIDER));
    assertNull(spec.control(WidgetControlsSpec.ADD));
    assertNotNull(spec.control(WidgetControlsSpec.CONFIGURE));
  }

  @Test
  public void linesAndLabels() {
    assertEquals("No widgets", WidgetControlsSpec.summary(0, 0));
    assertEquals("1 widget, 1 being set up", WidgetControlsSpec.summary(1, 1));
    assertEquals("2×1", WidgetControlsSpec.about(2, 1, false, null));
    assertEquals(
        "4×2, set up when added: Tasks", WidgetControlsSpec.about(4, 2, true, "Tasks"));
    assertEquals(
        Arrays.asList("Today", "Today (2)", "Task list"),
        WidgetControlsSpec.distinct(Arrays.asList("Today", "Today", "Task list")));
  }
}
