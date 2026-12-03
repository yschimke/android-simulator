package ee.schimke.composeai.simulator.gms.pay;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Google Pay control panel's controls, each named for the {@code pay} command field it sets.
 * No Android here: the panel previews describe it from this.
 */
public final class GmsPayControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-pay",
          "Google Pay",
          40,
          Arrays.asList(
              ControlSpec.toggle("readyToPay", "Ready to pay"),
              ControlSpec.toggle("payApiAvailable", "Pay API available"),
              ControlSpec.choice("outcome", "Next payment", "ok", "canceled", "developer_error", "error"),
              ControlSpec.text("cardNetwork", "Card network", 20),
              ControlSpec.text("cardLast4", "Card last 4", 4),
              ControlSpec.choice("savePassesOutcome", "Next pass save", "ok", "canceled", "error"),
              ControlSpec.status("passes", "Saved passes"),
              ControlSpec.action("clear", "Reset")));

  private GmsPayControlsSpec() {}
}
