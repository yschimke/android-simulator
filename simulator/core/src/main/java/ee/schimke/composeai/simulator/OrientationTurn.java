package ee.schimke.composeai.simulator;

/**
 * Which way the display turns for the top activity's requested orientation ({@link
 * DeviceDisplay}): free of the framework, so it is tested on the JVM.
 */
final class OrientationTurn {
  private OrientationTurn() {}

  /** {@link #turnFor}'s answer when the display goes back to the rotation the user left it at. */
  static final String RETURN = "return";

  /**
   * How the display turns for the top activity's requested orientation: {@code landscape} or
   * {@code portrait} for one locked to the orientation the display is not in, {@link #RETURN} for
   * an unlocked one when the display had turned for a locked one ([rotatedFrom] set), else null.
   * Only a phone (tablets and foldables included) turns: a TV, car or headset keeps its display and
   * letterboxes the app, and so does a desktop window, which is freeform.
   */
  static String turnFor(
      int requested,
      boolean landscapeNow,
      FormFactor formFactor,
      String preset,
      Integer rotatedFrom) {
    if (formFactor != FormFactor.PHONE || "desktop".equals(preset)) return null;
    switch (requested) {
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_LANDSCAPE:
        return landscapeNow ? null : "landscape";
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_PORTRAIT:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_REVERSE_PORTRAIT:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT:
        return landscapeNow ? "portrait" : null;
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED:
      case android.content.pm.ActivityInfo.SCREEN_ORIENTATION_BEHIND:
        return null;
      default:
        return rotatedFrom == null ? null : RETURN;
    }
  }
}
