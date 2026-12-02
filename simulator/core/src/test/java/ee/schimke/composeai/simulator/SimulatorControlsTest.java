package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.plugin.ControlPanel;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class SimulatorControlsTest {

  /** A panel over two fields, as a plugin would bind its own state. */
  static class Steps implements ControlPanel {
    long steps = 100;
    boolean active;
    final List<JSONObject> applied = new ArrayList<>();

    @Override
    public String id() {
      return "steps";
    }

    @Override
    public String title() {
      return "Steps";
    }

    @Override
    public List<ControlSpec> controls() {
      return Arrays.asList(
          ControlSpec.integer("steps", "Steps", 0, 1000), ControlSpec.action("reset", "Reset"));
    }

    @Override
    public JSONObject values() {
      try {
        return new JSONObject().put("steps", steps);
      } catch (org.json.JSONException e) {
        throw new IllegalStateException(e);
      }
    }

    @Override
    public boolean isActive() {
      return active;
    }

    @Override
    public void setValues(JSONObject values) throws Exception {
      applied.add(values);
      if (values.has("steps")) steps = values.getLong("steps");
      if (values.optBoolean("reset")) steps = 0;
    }
  }

  private final Steps panel = new Steps();
  private final Protocol protocol = Protocol.create();
  private final List<JSONObject> events = new ArrayList<>();
  private long now = 1;

  @Before
  public void setUp() {
    SimulatorControls.reset();
    SimulatorControls.register(panel);
    protocol.addListener(events::add);
  }

  @After
  public void tearDown() {
    SimulatorControls.reset();
  }

  private void poll() {
    SimulatorControls.poll(protocol, now);
    now += SimulatorControls.POLL_MILLIS * 1_000_000L;
  }

  @Test
  public void listDescribesPanelsWithControlsAndValues() throws Exception {
    JSONArray panels = SimulatorControls.command(new JSONObject()).getJSONArray("panels");
    assertEquals(1, panels.length());
    JSONObject p = panels.getJSONObject(0);
    assertEquals("steps", p.getString("id"));
    assertFalse(p.getBoolean("active"));
    assertEquals(100, p.getJSONObject("values").getLong("steps"));
    JSONObject control = p.getJSONArray("controls").getJSONObject(0);
    assertEquals("integer", control.getString("type"));
    assertEquals(1000, control.getLong("max"));
  }

  @Test
  public void setChecksAndAppliesValues() throws Exception {
    JSONObject reply =
        SimulatorControls.command(
            new JSONObject().put("op", "set").put("panel", "steps").put("key", "steps").put("value", 250));
    assertEquals(250, panel.steps);
    assertEquals(250, reply.getJSONObject("panel").getJSONObject("values").getLong("steps"));

    SimulatorControls.command(
        new JSONObject()
            .put("op", "set")
            .put("panel", "steps")
            .put("values", new JSONObject().put("reset", true)));
    assertEquals(0, panel.steps);

    assertThrows(
        IllegalArgumentException.class,
        () ->
            SimulatorControls.command(
                new JSONObject()
                    .put("op", "set")
                    .put("panel", "steps")
                    .put("values", new JSONObject().put("steps", 5000))));
    assertThrows(
        IllegalArgumentException.class,
        () ->
            SimulatorControls.command(
                new JSONObject()
                    .put("op", "set")
                    .put("panel", "steps")
                    .put("values", new JSONObject().put("other", 1))));
    assertEquals(2, panel.applied.size());
  }

  @Test
  public void pollEmitsWhenActivityOrValuesChange() throws Exception {
    poll();
    assertEquals(1, events.size());
    assertEquals("controls", events.get(0).getString("event"));

    poll();
    assertEquals("nothing changed", 1, events.size());

    panel.active = true;
    poll();
    assertEquals(2, events.size());
    assertTrue(events.get(1).getJSONObject("panel").getBoolean("active"));

    panel.steps = 101;
    poll();
    assertEquals(3, events.size());
    assertEquals(101, events.get(2).getJSONObject("panel").getJSONObject("values").getLong("steps"));
  }

  @Test
  public void aChangeMadeBySetOrSeenByListStillReachesEveryClient() throws Exception {
    poll();
    // One client sets a value and another lists the panels: neither reply reaches the rest, so
    // the next poll still sends the change as an event.
    SimulatorControls.command(
        new JSONObject().put("op", "set").put("panel", "steps").put("key", "steps").put("value", 7));
    SimulatorControls.command(new JSONObject());
    poll();
    assertEquals(2, events.size());
    assertEquals(7, events.get(1).getJSONObject("panel").getJSONObject("values").getLong("steps"));
    poll();
    assertEquals(2, events.size());
  }

  @Test
  public void aPanelCanSupplyItsOwnDocument() throws Exception {
    JSONObject generated =
        SimulatorControls.command(
            new JSONObject().put("op", "document").put("panel", "steps"));
    assertTrue(generated.isNull("document"));
    assertFalse(
        SimulatorControls.command(new JSONObject())
            .getJSONArray("panels")
            .getJSONObject(0)
            .getBoolean("document"));

    Steps own =
        new Steps() {
          @Override
          public byte[] document() {
            return new byte[] {1, 2, 3};
          }
        };
    SimulatorControls.register(own);
    assertTrue(
        SimulatorControls.command(new JSONObject())
            .getJSONArray("panels")
            .getJSONObject(0)
            .getBoolean("document"));
    assertEquals(
        "AQID",
        SimulatorControls.command(new JSONObject().put("op", "document").put("panel", "steps"))
            .getString("document"));
  }

  @Test
  public void pollIsThrottled() {
    SimulatorControls.poll(protocol, 1);
    panel.active = true;
    SimulatorControls.poll(protocol, 2);
    assertEquals(1, events.size());
  }

  @Test
  public void locationUsageSignals() {
    assertFalse(SimulatorControls.locationInUse());
    SimulatorControls.addLocationUsage(() -> false);
    SimulatorControls.addLocationUsage(
        () -> {
          throw new IllegalStateException("broken plugin");
        });
    assertFalse(SimulatorControls.locationInUse());
    SimulatorControls.addLocationUsage(() -> true);
    assertTrue(SimulatorControls.locationInUse());
  }
}
