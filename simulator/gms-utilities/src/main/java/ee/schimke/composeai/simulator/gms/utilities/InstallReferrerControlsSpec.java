package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Install Referrer control panel's controls, each named for the {@code referrer} command field
 * it sets. No Android here: the panel previews describe it from this.
 */
public final class InstallReferrerControlsSpec {
  /** 2100-01-01T00:00:00Z: the timestamps' upper bound, in seconds. */
  private static final long MAX_SECONDS = 4_102_444_800L;

  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "play-install-referrer",
          "Install referrer",
          95,
          Arrays.asList(
              ControlSpec.text("referrer", "Referrer", 200),
              ControlSpec.integer("clickTimestampSeconds", "Click time", 0, MAX_SECONDS)
                  .withUnit("s"),
              ControlSpec.integer("installBeginTimestampSeconds", "Install begin", 0, MAX_SECONDS)
                  .withUnit("s"),
              ControlSpec.toggle("instantParam", "Google Play Instant"),
              ControlSpec.choice(
                  "responseCode",
                  "Connection",
                  "ok",
                  "feature_not_supported",
                  "service_unavailable",
                  "developer_error",
                  "service_disconnected",
                  "permission_error"),
              ControlSpec.action("clear", "Reset")));

  private InstallReferrerControlsSpec() {}
}
