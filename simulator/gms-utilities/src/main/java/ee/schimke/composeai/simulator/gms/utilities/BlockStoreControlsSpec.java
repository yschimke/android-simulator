package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Block Store control panel's controls, each named for the {@code blockstore} command field it
 * sets. No Android here: the panel previews describe it from this.
 */
public final class BlockStoreControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-blockstore",
          "Block Store",
          90,
          Arrays.asList(
              ControlSpec.toggle("e2ee", "End-to-end encryption"),
              ControlSpec.status("entries", "Entries"),
              ControlSpec.status("packages", "Packages"),
              ControlSpec.action("clear", "Reset")));

  private BlockStoreControlsSpec() {}
}
