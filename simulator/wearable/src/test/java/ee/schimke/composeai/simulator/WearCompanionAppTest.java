package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import org.junit.After;
import org.junit.Test;

public class WearCompanionAppTest {

  @After
  public void reset() {
    System.clearProperty(WearCompanionApp.PROPERTY);
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  @Test
  public void aPhoneAloneHasNoCompanionAndAPairedOneThePixelWatchApp() {
    assertEquals(WearCompanionApp.Kind.NONE, WearCompanionApp.resolve(null, false));
    assertEquals(WearCompanionApp.Kind.NONE, WearCompanionApp.resolve(" ", false));
    assertEquals(WearCompanionApp.Kind.PIXEL, WearCompanionApp.resolve(null, true));
  }

  @Test
  public void anExplicitChoiceWinsEitherWay() {
    assertEquals(WearCompanionApp.Kind.NONE, WearCompanionApp.resolve("none", true));
    assertEquals(WearCompanionApp.Kind.SAMSUNG, WearCompanionApp.resolve("samsung", false));
    assertEquals(WearCompanionApp.Kind.WEAR_OS, WearCompanionApp.resolve("WearOS", false));
    assertEquals(WearCompanionApp.Kind.WEAR_OS, WearCompanionApp.resolve("wear-os", false));
    assertEquals(WearCompanionApp.Kind.SAMSUNG, WearCompanionApp.resolve("galaxy", false));
    assertEquals(WearCompanionApp.Kind.PIXEL, WearCompanionApp.resolve("pixel_watch", false));
  }

  @Test
  public void anUnknownChoiceNamesTheKnownOnes() {
    try {
      WearCompanionApp.Kind.parse("fitbit");
      fail();
    } catch (IllegalArgumentException e) {
      assertTrue(e.getMessage(), e.getMessage().contains("none, pixel, samsung, wearos"));
    }
  }

  @Test
  public void eachCompanionIsItsRealPackage() {
    assertNull(WearCompanionApp.Kind.NONE.packageName);
    assertFalse(WearCompanionApp.Kind.NONE.installed());
    assertEquals(
        "com.google.android.apps.wear.companion", WearCompanionApp.Kind.PIXEL.packageName);
    assertEquals(
        "com.samsung.android.app.watchmanager", WearCompanionApp.Kind.SAMSUNG.packageName);
    assertEquals("com.google.android.wearable.app", WearCompanionApp.Kind.WEAR_OS.packageName);
  }

  @Test
  public void aPhoneWithoutACompanionHasNoWearableApiButAWatchAlwaysDoes() {
    System.setProperty(WearCompanionApp.PROPERTY, "none");
    assertEquals(PlayServices.API_UNAVAILABLE, WearCompanionApp.apiStatus(false));
    assertEquals(PlayServices.SUCCESS, WearCompanionApp.apiStatus(true));
    System.setProperty(WearCompanionApp.PROPERTY, "samsung");
    assertEquals(PlayServices.SUCCESS, WearCompanionApp.apiStatus(false));
  }

  @Test
  public void brokenPlayServicesFailTheApiWhateverTheCompanion() {
    System.setProperty(WearCompanionApp.PROPERTY, "pixel");
    PlayServices.set(PlayServices.State.NONE);
    assertEquals(PlayServices.SERVICE_MISSING, WearCompanionApp.apiStatus(false));
    assertEquals(PlayServices.SERVICE_MISSING, WearCompanionApp.apiStatus(true));
  }

  @Test
  public void theFailureReadsAsPlayServicesWordsIt() {
    assertEquals(
        "API: Wearable.API is not available on this device. Connection failed with: "
            + "ConnectionResult{statusCode=API_UNAVAILABLE, resolution=null, message=null}",
        WearCompanionApp.unavailableMessage(PlayServices.API_UNAVAILABLE));
  }
}
