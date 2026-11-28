package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.json.JSONObject;
import org.junit.After;
import org.junit.Test;

public class SystemImageProfileTest {

  @After
  public void tearDown() {
    SystemImageProfile.setForTest(null);
  }

  @Test
  public void parsesCanonicalIdsAndAliases() {
    assertEquals(SystemImageProfile.AOSP, SystemImageProfile.parse("aosp"));
    assertEquals(SystemImageProfile.AOSP, SystemImageProfile.parse("default"));
    assertEquals(SystemImageProfile.AOSP_ATD, SystemImageProfile.parse("aosp_atd"));
    assertEquals(SystemImageProfile.AOSP_ATD, SystemImageProfile.parse("atd"));
    assertEquals(SystemImageProfile.AOSP_ATD, SystemImageProfile.parse("aosp-atd"));
    assertEquals(SystemImageProfile.GOOGLE_APIS, SystemImageProfile.parse("google_apis"));
    assertEquals(SystemImageProfile.GOOGLE_APIS, SystemImageProfile.parse("google"));
    assertEquals(SystemImageProfile.GOOGLE_APIS, SystemImageProfile.parse("gms"));
    assertEquals(SystemImageProfile.GOOGLE_ATD, SystemImageProfile.parse("google_atd"));
    assertEquals(
        SystemImageProfile.GOOGLE_APIS_PLAYSTORE,
        SystemImageProfile.parse("google_apis_playstore"));
    assertEquals(SystemImageProfile.GOOGLE_APIS_PLAYSTORE, SystemImageProfile.parse("playstore"));
    assertEquals(SystemImageProfile.GOOGLE_APIS_PLAYSTORE, SystemImageProfile.parse("play"));
  }

  @Test
  public void gatesGmsPlayStoreAndAtdByProfile() {
    assertFalse(SystemImageProfile.AOSP.supports(SystemImageProfile.Capability.GMS, 35));
    assertFalse(SystemImageProfile.AOSP.supports(SystemImageProfile.Capability.PLAY_STORE, 35));
    assertFalse(SystemImageProfile.AOSP.supports(SystemImageProfile.Capability.ATD, 35));

    assertFalse(SystemImageProfile.AOSP_ATD.supports(SystemImageProfile.Capability.GMS, 35));
    assertTrue(SystemImageProfile.AOSP_ATD.supports(SystemImageProfile.Capability.ATD, 35));

    assertTrue(SystemImageProfile.GOOGLE_APIS.supports(SystemImageProfile.Capability.GMS, 35));
    assertFalse(
        SystemImageProfile.GOOGLE_APIS.supports(SystemImageProfile.Capability.PLAY_STORE, 35));

    assertTrue(SystemImageProfile.GOOGLE_ATD.supports(SystemImageProfile.Capability.GMS, 35));
    assertFalse(
        SystemImageProfile.GOOGLE_ATD.supports(SystemImageProfile.Capability.PLAY_STORE, 35));
    assertTrue(SystemImageProfile.GOOGLE_ATD.supports(SystemImageProfile.Capability.ATD, 35));

    assertTrue(
        SystemImageProfile.GOOGLE_APIS_PLAYSTORE.supports(SystemImageProfile.Capability.GMS, 35));
    assertTrue(
        SystemImageProfile.GOOGLE_APIS_PLAYSTORE.supports(
            SystemImageProfile.Capability.PLAY_STORE, 35));
  }

  @Test
  public void gatesPlatformAndMainlineCapabilitiesByApiLevel() {
    // Health Connect: Mainline platform module on API 34+ (even on AOSP), Play Store app on 26..33.
    assertFalse(SystemImageProfile.AOSP.supportsHealthConnect(33));
    assertTrue(SystemImageProfile.AOSP.supportsHealthConnect(34));
    assertFalse(SystemImageProfile.GOOGLE_APIS.supportsHealthConnect(33));
    assertTrue(SystemImageProfile.GOOGLE_APIS.supportsHealthConnect(34));
    assertTrue(SystemImageProfile.GOOGLE_APIS_PLAYSTORE.supportsHealthConnect(33));
    assertTrue(SystemImageProfile.GOOGLE_APIS_PLAYSTORE.supportsHealthConnect(34));

    // Credential Manager platform module starts at API 34.
    assertFalse(
        SystemImageProfile.AOSP.supports(
            SystemImageProfile.Capability.CREDENTIAL_MANAGER_PLATFORM, 33));
    assertTrue(
        SystemImageProfile.AOSP.supports(
            SystemImageProfile.Capability.CREDENTIAL_MANAGER_PLATFORM, 34));

    JSONObject desc = SystemImageProfile.GOOGLE_APIS.describe(34);
    assertEquals("google_apis", desc.optString("profile"));
    assertEquals(34, desc.optInt("sdk"));
    assertTrue(desc.optBoolean("hasGms"));
    assertFalse(desc.optBoolean("hasPlayStore"));
  }
}
