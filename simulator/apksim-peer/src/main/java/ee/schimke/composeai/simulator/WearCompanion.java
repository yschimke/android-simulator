package ee.schimke.composeai.simulator;

import android.app.Application;

/**
 * apksim's stand-in for the watch's companion flows (remote auth, phone-side activities through
 * wear-phone-interactions), which the Robolectric simulator answers with shadows. Not yet on
 * apksim: they are not installed, and an answer goes nowhere.
 */
final class WearCompanion {
  static final int NO_ERROR = -1;

  private WearCompanion() {}

  static void install(Application app, DataLayer node) {}

  static void answer(Object callback, String responseUrl, int errorCode) {}
}
