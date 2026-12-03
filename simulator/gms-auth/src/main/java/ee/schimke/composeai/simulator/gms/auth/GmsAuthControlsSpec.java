package ee.schimke.composeai.simulator.gms.auth;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Google sign-in control panel's controls, each named for the {@code auth} command field it
 * sets. No Android here: the panel previews describe it from this.
 */
public final class GmsAuthControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "gms-auth",
          "Google sign-in",
          30,
          Arrays.asList(
              ControlSpec.toggle("signedIn", "Signed in"),
              ControlSpec.text("email", "Email", 100),
              ControlSpec.text("displayName", "Display name", 60),
              ControlSpec.toggle("authorized", "Returning user"),
              ControlSpec.integer("errorCode", "Error code", 0, 99999),
              ControlSpec.toggle("fidoAvailable", "FIDO available"),
              ControlSpec.status("account", "Signed in as"),
              ControlSpec.status("sms", "SMS retriever"),
              ControlSpec.action("clear", "Reset")));

  private GmsAuthControlsSpec() {}
}
