package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;

/**
 * What the simulator's own control panels offer: their ids, titles, order and controls, apart from
 * the sandbox classes that bind them to device state ({@link LocationControls}, and on a watch
 * {@code HealthControls}). Nothing here touches Android, so a host can describe a built-in panel
 * without a simulator: the desktop's panel previews draw them from these.
 */
public final class BuiltInControlPanels {

  /** One built-in panel's description. */
  public static final class Panel {
    public final String id;
    public final String title;
    public final int order;
    public final List<ControlSpec> controls;

    Panel(String id, String title, int order, List<ControlSpec> controls) {
      this.id = id;
      this.title = title;
      this.order = order;
      this.controls = Collections.unmodifiableList(controls);
    }
  }

  /** The device's location fix, as the {@code location} command sets it. */
  public static final Panel LOCATION =
      new Panel(
          "location",
          "Location",
          10,
          Arrays.asList(
              ControlSpec.number("lat", "Latitude", -90, 90, 0.0001).withUnit("°"),
              ControlSpec.number("lng", "Longitude", -180, 180, 0.0001).withUnit("°"),
              ControlSpec.number("accuracy", "Accuracy", 0, 5_000, 1).withUnit("m"),
              ControlSpec.number("altitude", "Altitude", -500, 9_000, 1).withUnit("m"),
              ControlSpec.number("speed", "Speed", 0, 100, 0.1).withUnit("m/s"),
              ControlSpec.number("bearing", "Bearing", 0, 360, 1).withUnit("°")));

  /** A watch's heart rate and daily totals, as the {@code health} command sets them. */
  public static final Panel HEALTH_SERVICES =
      new Panel(
          "whs",
          "Health Services",
          20,
          Arrays.asList(
              ControlSpec.integer("heartRate", "Heart rate", 30, 220).withUnit("bpm"),
              ControlSpec.integer("steps", "Steps today", 0, 100_000),
              ControlSpec.number("distanceMeters", "Distance today", 0, 100_000, 10)
                  .withUnit("m"),
              ControlSpec.number("calories", "Calories today", 0, 10_000, 1).withUnit("kcal"),
              ControlSpec.number("floors", "Floors today", 0, 500, 1)));

  /** Every built-in panel, in display order. */
  public static final List<Panel> ALL =
      Collections.unmodifiableList(Arrays.asList(LOCATION, HEALTH_SERVICES));

  private BuiltInControlPanels() {}
}
