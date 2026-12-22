package ee.schimke.composeai.simulator.firebase;

import ee.schimke.composeai.simulator.plugin.ControlPanelSpec;
import ee.schimke.composeai.simulator.plugin.ControlSpec;
import java.util.Arrays;

/**
 * The Firebase control panel's controls: what the {@code firebase} command's status reports, and
 * its actions that need no fields, each keyed by its {@code action} name. No Android here: the
 * panel previews describe it from this.
 */
public final class FirebaseControlsSpec {
  public static final ControlPanelSpec SPEC =
      new ControlPanelSpec(
          "firebase",
          "Firebase",
          85,
          Arrays.asList(
              ControlSpec.status("project", "Project"),
              ControlSpec.status("emulators", "Emulators connected"),
              ControlSpec.toggle("authEmulator", "Auth emulator"),
              ControlSpec.status("fcmToken", "FCM token").inGroup("Messaging"),
              ControlSpec.action("fcmRotateToken", "Rotate token").inGroup("Messaging"),
              ControlSpec.status("remoteConfig", "Remote Config overrides"),
              ControlSpec.status("analyticsEvents", "Analytics events").inGroup("Telemetry"),
              ControlSpec.status("crashes", "Crashlytics exceptions").inGroup("Telemetry"),
              ControlSpec.action("analyticsClear", "Clear analytics").inGroup("Telemetry"),
              ControlSpec.action("crashlyticsClear", "Clear crashes").inGroup("Telemetry")));

  private FirebaseControlsSpec() {}
}
