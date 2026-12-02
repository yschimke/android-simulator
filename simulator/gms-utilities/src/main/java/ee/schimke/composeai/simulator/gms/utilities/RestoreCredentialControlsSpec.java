package ee.schimke.composeai.simulator.gms.utilities;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Restore Credentials control panel's controls, each named for the {@code restoreCredential}
 * command field it sets. No Android here: the panel previews describe it from this.
 */
public final class RestoreCredentialControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-restore-credential",
          "Restore credentials",
          92,
          Arrays.asList(
              ControlSpec.choice("assetLinksMode", "Asset links", "report", "enforce", "off"),
              ControlSpec.status("credentials", "Credentials"),
              ControlSpec.status("lastCall", "Last call"),
              ControlSpec.action("clear", "Clear app's key")));

  private RestoreCredentialControlsSpec() {}
}
