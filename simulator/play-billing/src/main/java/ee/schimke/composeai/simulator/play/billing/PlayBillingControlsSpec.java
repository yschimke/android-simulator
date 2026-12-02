package ee.schimke.composeai.simulator.play.billing;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Play Billing control panel's controls, each named for the {@code billing} command field it
 * sets. No Android here: the panel previews describe it from this.
 */
public final class PlayBillingControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "play-billing",
          "Play Billing",
          35,
          Arrays.asList(
              ControlSpec.toggle("available", "Billing available"),
              ControlSpec.text("countryCode", "Play country", 2),
              ControlSpec.choice(
                  "outcome",
                  "Next purchase",
                  "ok",
                  "pending",
                  "user_canceled",
                  "billing_unavailable",
                  "item_unavailable",
                  "item_already_owned",
                  "error"),
              ControlSpec.status("products", "Products"),
              ControlSpec.status("purchases", "Purchases"),
              ControlSpec.action("clear", "Reset")));

  private PlayBillingControlsSpec() {}
}
