package ee.schimke.composeai.simulator.splash;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class SplashSpecTest {
  @Test
  public void iconSizesFollowThePlatform() {
    // 240 dp grid in a 160 dp circle with an icon background; 288 dp in 192 dp without.
    assertEquals(240, SplashSpec.iconGridPx(1f, true));
    assertEquals(160, SplashSpec.maskDiameterPx(SplashSpec.iconGridPx(1f, true)));
    assertEquals(288, SplashSpec.iconGridPx(1f, false));
    assertEquals(192, SplashSpec.maskDiameterPx(SplashSpec.iconGridPx(1f, false)));
    assertEquals(630, SplashSpec.iconGridPx(2.625f, true));
  }

  @Test
  public void transparentIsUnset() {
    assertFalse(SplashSpec.isSet(0x00000000));
    assertFalse(SplashSpec.isSet(0x00ffffff));
    assertTrue(SplashSpec.isSet(0xff0f1317));
  }

  @Test
  public void similarColorsBlend() {
    assertTrue(SplashSpec.similar(0xffffffff, 0xfffafafa));
    assertFalse(SplashSpec.similar(0xff03a9f4, 0xffffffff));
  }

  @Test
  public void launchesThatShowASplash() {
    assertTrue(SplashSpec.shows(false, true, false, false, false));
    assertTrue(SplashSpec.shows(false, false, true, false, false));
    assertFalse(
        "an activity started from inside the app",
        SplashSpec.shows(false, false, false, false, false));
    assertFalse("configuration change", SplashSpec.shows(true, true, true, false, false));
    assertFalse("translucent", SplashSpec.shows(false, true, true, true, false));
    assertFalse("no display", SplashSpec.shows(false, true, true, false, true));
  }
}
