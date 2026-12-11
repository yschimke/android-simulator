package ee.schimke.composeai.simulator;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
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

  /** Quick-pick place names shown in the built-in {@code location} control panel. */
  public static final List<String> LOCATION_PRESETS =
      Collections.unmodifiableList(
          Arrays.asList(
              "Mountain View",
              "London",
              "New York",
              "San Francisco",
              "Paris",
              "Berlin",
              "Tokyo",
              "Sydney",
              "Tallinn",
              "Custom"));

  /**
   * The device's location fix, as the {@code location} command sets it. Featured: hosts offer it
   * whether or not the app has asked for a location yet.
   */
  public static final ControlPanelSpec LOCATION =
      new ControlPanelSpec(
          "location",
          "Location",
          10,
          Arrays.asList(
              ControlSpec.choice("place", "Place", LOCATION_PRESETS.toArray(new String[0])),
              ControlSpec.number("lat", "Latitude", -90, 90, 0.0001).withUnit("°"),
              ControlSpec.number("lng", "Longitude", -180, 180, 0.0001).withUnit("°"),
              ControlSpec.number("accuracy", "Accuracy", 0, 5_000, 1).withUnit("m"),
              ControlSpec.number("altitude", "Altitude", -500, 9_000, 1).withUnit("m"),
              ControlSpec.number("speed", "Speed", 0, 100, 0.1).withUnit("m/s"),
              ControlSpec.number("bearing", "Bearing", 0, 360, 1).withUnit("°")),
          /* featured= */ true);

  /**
   * A watch's heart rate and daily totals, as the {@code health} command sets them, and the
   * exercise in progress: its state, laps, active time and totals, with the buttons a watch's
   * exercise app offers (pause, resume, lap, end), as the {@code whs} command drives them.
   * Featured: a watch's sensors are worth setting before the app first reads them.
   */
  public static final ControlPanelSpec HEALTH_SERVICES =
      new ControlPanelSpec(
          "whs",
          "Health Services",
          20,
          Arrays.asList(
              ControlSpec.integer("heartRate", "Heart rate", 30, 220).withUnit("bpm"),
              ControlSpec.integer("steps", "Steps today", 0, 100_000),
              ControlSpec.number("distanceMeters", "Distance today", 0, 100_000, 10)
                  .withUnit("m"),
              ControlSpec.number("calories", "Calories today", 0, 10_000, 1).withUnit("kcal"),
              ControlSpec.number("floors", "Floors today", 0, 500, 1),
              // The exercise in progress, as Health Services reports it to the app.
              ControlSpec.status("exercise", "Exercise").inGroup("Exercise"),
              ControlSpec.status("laps", "Laps").inGroup("Exercise"),
              ControlSpec.status("activeTime", "Active time").inGroup("Exercise"),
              ControlSpec.status("exerciseTotals", "This exercise").inGroup("Exercise"),
              ControlSpec.action("pause", "Pause").inGroup("Exercise"),
              ControlSpec.action("resume", "Resume").inGroup("Exercise"),
              ControlSpec.action("lap", "Lap").inGroup("Exercise"),
              ControlSpec.action("end", "End exercise").inGroup("Exercise")),
          /* featured= */ true);

  /**
   * A TV's remote: its D-pad, select, Back, Home and play/pause, each pressed as the {@code key}
   * command presses it, and the last key pressed. On a TV launch, whose app has no touchscreen.
   */
  public static final ControlPanelSpec TV_REMOTE =
      new ControlPanelSpec(
          "tv-remote",
          "TV remote",
          5,
          Arrays.asList(
              ControlSpec.action("DPAD_UP", "▲").inGroup("D-pad"),
              ControlSpec.action("DPAD_LEFT", "◀").inGroup("D-pad"),
              ControlSpec.action("DPAD_CENTER", "● Select").inGroup("D-pad"),
              ControlSpec.action("DPAD_RIGHT", "▶").inGroup("D-pad"),
              ControlSpec.action("DPAD_DOWN", "▼").inGroup("D-pad"),
              ControlSpec.action("BACK", "Back").inGroup("Buttons"),
              ControlSpec.action("HOME", "Home").inGroup("Buttons"),
              ControlSpec.action("MEDIA_PLAY_PAUSE", "Play / pause").inGroup("Buttons"),
              ControlSpec.status("lastKey", "Last key")));

  /** Every built-in panel, in display order. */
  public static final List<ControlPanelSpec> ALL =
      Collections.unmodifiableList(Arrays.asList(TV_REMOTE, LOCATION, HEALTH_SERVICES));

  private BuiltInControlPanels() {}
}
