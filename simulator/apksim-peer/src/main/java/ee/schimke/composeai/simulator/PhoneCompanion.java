package ee.schimke.composeai.simulator;

import android.app.Application;

/**
 * apksim's stand-in for the phone's Wear OS companion app, which the Robolectric simulator
 * installs as a package through Robolectric's package manager. apksim has no such package; the
 * Data Layer still pairs, as {@link WearCompanionApp#current()} says it does.
 */
final class PhoneCompanion {
  private PhoneCompanion() {}

  static void install(Application app, WearCompanionApp.Kind kind) {}
}
