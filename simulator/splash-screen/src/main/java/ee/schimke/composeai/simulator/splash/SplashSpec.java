package ee.schimke.composeai.simulator.splash;

/**
 * The Android 12 splash screen's measurements and rules, free of the framework so they are tested
 * on the JVM. The sizes are the platform's ({@code SplashscreenContentDrawer} and the documented
 * splash screen dimensions): an icon is drawn on a 108-unit adaptive icon grid, 240 dp across when
 * it has an icon background (masked to a 160 dp circle) and 288 dp across when it has none (192 dp
 * circle), and a branding image sits 200 × 80 dp at the bottom.
 */
final class SplashSpec {
  private SplashSpec() {}

  /** The icon's grid, in dp, with an icon background. */
  static final float ICON_GRID_DP = 240f;

  /** The icon's grid, in dp, with no icon background: the platform's {@code 192f / 160}. */
  static final float NO_BACKGROUND_ICON_GRID_DP = 288f;

  /** The circle an icon is masked to: the adaptive icon's 72 of 108 units. */
  static final float MASK_FRACTION = 72f / 108f;

  static final float BRANDING_WIDTH_DP = 200f;
  static final float BRANDING_HEIGHT_DP = 80f;
  static final float BRANDING_BOTTOM_MARGIN_DP = 60f;

  /** The icon grid's side in px at [density], with or without an icon background. */
  static int iconGridPx(float density, boolean iconBackground) {
    return Math.round((iconBackground ? ICON_GRID_DP : NO_BACKGROUND_ICON_GRID_DP) * density);
  }

  /** The diameter in px of the circle a grid of [gridPx] is masked to. */
  static int maskDiameterPx(int gridPx) {
    return Math.round(gridPx * MASK_FRACTION);
  }

  /** Whether a color is set: the platform themes default these attributes to transparent. */
  static boolean isSet(int argb) {
    return (argb >>> 24) != 0;
  }

  /**
   * Whether an adaptive icon's background [layer] reads as the splash [background], so the
   * platform draws the icon's foreground alone, unmasked, on the bigger grid. Its own test is in
   * HSV ({@code isRgbSimilarInHsv}); this is the same idea in RGB: each channel within 10%.
   */
  static boolean similar(int layer, int background) {
    return Math.abs(((layer >> 16) & 0xff) - ((background >> 16) & 0xff)) <= 25
        && Math.abs(((layer >> 8) & 0xff) - ((background >> 8) & 0xff)) <= 25
        && Math.abs((layer & 0xff) - (background & 0xff)) <= 25;
  }

  /**
   * Whether a launch shows a splash: an activity started from the launcher ({@code MAIN} + {@code
   * LAUNCHER}), or by any intent while none of the app's activities is alive (a cold or warm start,
   * a restore after process death included), whose window is not translucent or hidden, as the
   * platform shows no starting window for those. An activity recreated for a configuration change
   * gets none.
   */
  static boolean shows(
      boolean configurationChange,
      boolean launcherIntent,
      boolean noneAlive,
      boolean translucent,
      boolean noDisplay) {
    if (configurationChange || translucent || noDisplay) return false;
    return launcherIntent || noneAlive;
  }
}
