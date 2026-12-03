package ee.schimke.composeai.simulator.gms.cast;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Cast control panel's controls, each named for the {@code cast} command field or action it
 * sets: the session, the receiver's playback and volume. No Android here: the panel previews
 * describe it from this.
 */
public final class GmsCastControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-cast",
          "Cast",
          50,
          Arrays.asList(
              ControlSpec.status("session", "Session"),
              ControlSpec.action("connect", "Connect").inGroup("Session"),
              ControlSpec.action("disconnect", "Disconnect").inGroup("Session"),
              ControlSpec.status("player", "Player"),
              ControlSpec.action("play", "Play").inGroup("Playback"),
              ControlSpec.action("pause", "Pause").inGroup("Playback"),
              ControlSpec.number("volume", "Volume", 0, 1, 0.05).inGroup("Playback"),
              ControlSpec.toggle("mute", "Muted").inGroup("Playback"),
              ControlSpec.action("clear", "Reset")));

  private GmsCastControlsSpec() {}
}
