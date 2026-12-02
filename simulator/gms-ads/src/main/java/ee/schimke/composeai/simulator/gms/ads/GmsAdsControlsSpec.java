package ee.schimke.composeai.simulator.gms.ads;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Ads control panel's controls, each named for the {@code ads} command field it sets. No
 * Android here: the panel previews describe it from this.
 */
public final class GmsAdsControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-ads",
          "Ads",
          45,
          Arrays.asList(
              ControlSpec.choice("adOutcome", "Next ad load", "ok", "error"),
              ControlSpec.integer("errorCode", "Load error code", 0, 99),
              ControlSpec.toggle("placeholder", "Show placeholder"),
              ControlSpec.text("adId", "Advertising ID", 36),
              ControlSpec.toggle("limitAdTracking", "Limit ad tracking"),
              ControlSpec.status("banners", "Banners"),
              ControlSpec.status("lastAd", "Last ad"),
              ControlSpec.action("clear", "Reset")));

  private GmsAdsControlsSpec() {}
}
