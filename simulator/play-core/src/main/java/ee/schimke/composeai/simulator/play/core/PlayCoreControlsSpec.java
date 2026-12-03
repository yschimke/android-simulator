package ee.schimke.composeai.simulator.play.core;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Play updates and review control panel's controls, each named for the {@code playCore}
 * command field it sets. No Android here: the panel previews describe it from this.
 */
public final class PlayCoreControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "play-core",
          "Play updates & review",
          75,
          Arrays.asList(
              ControlSpec.toggle("updateAvailable", "Update available").inGroup("Update"),
              ControlSpec.integer("availableVersionCode", "Version code", 0, 2_100_000_000)
                  .inGroup("Update"),
              ControlSpec.integer("stalenessDays", "Staleness", 0, 365)
                  .withUnit("days")
                  .inGroup("Update"),
              ControlSpec.integer("priority", "Priority", 0, 5).inGroup("Update"),
              ControlSpec.toggle("allowFlexible", "Allow flexible").inGroup("Update"),
              ControlSpec.toggle("allowImmediate", "Allow immediate").inGroup("Update"),
              ControlSpec.choice(
                      "installStatus",
                      "Install status",
                      "unknown",
                      "pending",
                      "downloading",
                      "downloaded",
                      "installing",
                      "installed",
                      "failed",
                      "canceled")
                  .inGroup("Install"),
              ControlSpec.choice("updateFlowOutcome", "Next update flow", "ok", "canceled", "error")
                  .inGroup("Install"),
              ControlSpec.status("download", "Downloaded").inGroup("Install"),
              ControlSpec.choice("reviewOutcome", "Next review request", "ok", "error")
                  .inGroup("Review"),
              ControlSpec.status("reviews", "Review prompts shown").inGroup("Review"),
              ControlSpec.action("clear", "Reset")));

  private PlayCoreControlsSpec() {}
}
