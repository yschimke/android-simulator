package ee.schimke.composeai.simulator;

import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_BEHIND;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_FULL_SENSOR;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_LOCKED;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_PORTRAIT;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED;
import static android.content.pm.ActivityInfo.SCREEN_ORIENTATION_USER_PORTRAIT;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

import org.junit.Test;

public class OrientationTurnTest {

  @Test
  public void aPhoneTurnsForAnActivityLockedToTheOtherOrientation() {
    // Pixel Wheels: sensorLandscape on a portrait phone.
    assertEquals(
        "landscape",
        OrientationTurn.turnFor(
            SCREEN_ORIENTATION_SENSOR_LANDSCAPE, false, FormFactor.PHONE, null, null));
    assertEquals(
        "landscape",
        OrientationTurn.turnFor(SCREEN_ORIENTATION_LANDSCAPE, false, FormFactor.PHONE, null, null));
    // A portrait-locked app on a landscape tablet.
    assertEquals(
        "portrait",
        OrientationTurn.turnFor(
            SCREEN_ORIENTATION_USER_PORTRAIT, true, FormFactor.PHONE, "tablet", null));
  }

  @Test
  public void aDisplayAlreadyInTheOrientationStays() {
    assertNull(
        OrientationTurn.turnFor(SCREEN_ORIENTATION_LANDSCAPE, true, FormFactor.PHONE, null, null));
    assertNull(
        OrientationTurn.turnFor(SCREEN_ORIENTATION_PORTRAIT, false, FormFactor.PHONE, null, null));
    assertNull(
        OrientationTurn.turnFor(SCREEN_ORIENTATION_LOCKED, false, FormFactor.PHONE, null, null));
    assertNull(
        OrientationTurn.turnFor(SCREEN_ORIENTATION_BEHIND, false, FormFactor.PHONE, null, null));
  }

  @Test
  public void anUnlockedActivityReturnsTheDisplayOnlyAfterATurn() {
    assertNull(
        OrientationTurn.turnFor(SCREEN_ORIENTATION_UNSPECIFIED, true, FormFactor.PHONE, null, null));
    assertEquals(
        OrientationTurn.RETURN,
        OrientationTurn.turnFor(SCREEN_ORIENTATION_UNSPECIFIED, true, FormFactor.PHONE, null, 0));
    assertEquals(
        OrientationTurn.RETURN,
        OrientationTurn.turnFor(SCREEN_ORIENTATION_FULL_SENSOR, true, FormFactor.PHONE, null, 0));
  }

  @Test
  public void otherFormFactorsAndADesktopWindowLetterbox() {
    for (FormFactor form :
        new FormFactor[] {FormFactor.TV, FormFactor.CAR, FormFactor.WEAR, FormFactor.XR}) {
      assertNull(
          form.toString(),
          OrientationTurn.turnFor(SCREEN_ORIENTATION_PORTRAIT, true, form, null, null));
    }
    assertNull(
        OrientationTurn.turnFor(SCREEN_ORIENTATION_PORTRAIT, true, FormFactor.PHONE, "desktop", null));
  }
}
