package ee.schimke.composeai.simulator.gms.utilities;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import ee.schimke.composeai.simulator.Credentials;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

/** The {@code passkeys} command's test knobs, on {@link PasskeySim} with no Android around it. */
public class PasskeySimTest {

  private static final String ACCOUNT = "simulator@example.com";
  private PasskeySim sim;

  @Before
  public void setUp() {
    sim = PasskeySim.installForTest(null);
    Credentials.googleAccounts =
        new Credentials.GoogleAccounts() {
          @Override
          public android.os.Bundle credential(android.os.Bundle option) {
            return null;
          }

          @Override
          public String describe(android.os.Bundle credential) {
            return "";
          }

          @Override
          public String account() {
            return ACCOUNT;
          }
        };
  }

  @After
  public void tearDown() {
    Credentials.googleAccounts = null;
    Credentials.passkeys = null;
  }

  private static String getJson() {
    return "{\"challenge\":\"Zw\",\"rpId\":\"example.com\"}";
  }

  @Test
  public void addSeedsAPasskeyAsIfMadeOnAnotherPhoneOfTheAccount() throws Exception {
    JSONObject state =
        sim.command(
            new JSONObject()
                .put(
                    "add",
                    new JSONObject()
                        .put("rpId", "example.com")
                        .put("userId", "dXNlcg")
                        .put("userName", "alice@example.com")));
    JSONObject added = state.getJSONObject("added");
    assertEquals("dXNlcg", added.getString("userId"));
    assertEquals("alice@example.com", added.getString("displayName"));
    assertEquals(ACCOUNT, added.getString("account"));
    assertEquals(91, java.util.Base64.getUrlDecoder().decode(added.getString("publicKey")).length);
    assertFalse(state.toString().contains("privateKey"));

    JSONArray candidates = sim.candidates(getJson());
    assertEquals(added.getString("credentialId"), candidates.getJSONObject(0).getString("credentialId"));
    JSONObject assertion =
        new JSONObject(sim.assertion("com.example", added.getString("credentialId"), getJson()));
    assertEquals("dXNlcg", assertion.getJSONObject("response").getString("userHandle"));
  }

  @Test
  public void timeoutFailsOneCreateAndLockedStaysUntilReset() throws Exception {
    sim.command(new JSONObject().put("timeout", true));
    assertEquals("timeout", sim.failure());
    assertNull("Once", sim.failure());

    sim.command(new JSONObject().put("add", new JSONObject().put("rpId", "example.com")));
    sim.command(new JSONObject().put("locked", true));
    assertEquals("locked", sim.failure());
    assertEquals("locked", sim.failure());
    sim.reset();
    assertNull(sim.failure());
    assertEquals("Reset deletes the account's passkeys", 0, sim.candidates(getJson()).length());
  }

  @Test
  public void theOtherDeviceHasPasskeysOfItsOwnAndAnswersCrossPlatform() throws Exception {
    JSONObject state =
        sim.command(
            new JSONObject()
                .put("otherDevice", true)
                .put("add", new JSONObject().put("rpId", "example.com").put("otherDevice", true)));
    assertTrue(state.getBoolean("otherDevice"));
    assertEquals(1, state.getJSONArray("otherDevicePasskeys").length());
    assertEquals("Not this phone's", 0, sim.candidates(getJson()).length());
    String id = sim.otherDeviceCandidates(getJson()).getJSONObject(0).getString("credentialId");
    JSONObject assertion = new JSONObject(sim.otherDeviceAssertion("com.example", id, getJson()));
    assertEquals("cross-platform", assertion.getString("authenticatorAttachment"));

    String create =
        "{\"challenge\":\"Yw\",\"rp\":{\"id\":\"example.com\"},\"user\":{\"id\":\"Ym9i\",\"name\":\"bob\"}}";
    JSONObject registration = new JSONObject(sim.registerOnOtherDevice("com.example", create));
    assertEquals("cross-platform", registration.getString("authenticatorAttachment"));
    assertEquals(2, sim.otherDeviceCandidates(getJson()).length());
  }

  @Test
  public void theNearbyPhoneHonoursExcludeCredentials() throws Exception {
    sim.command(new JSONObject().put("otherDevice", true));
    String create =
        "{\"challenge\":\"Yw\",\"rp\":{\"id\":\"example.com\"},\"user\":{\"id\":\"Ym9i\",\"name\":\"bob\"}}";
    String id = new JSONObject(sim.registerOnOtherDevice("com.example", create)).getString("id");
    String excluding =
        new JSONObject(create)
            .put("excludeCredentials", new JSONArray().put(new JSONObject().put("type", "public-key").put("id", id)))
            .toString();
    assertTrue(sim.otherDeviceExcluded(excluding));
    try {
      sim.registerOnOtherDevice("com.example", excluding);
      throw new AssertionError("excluded");
    } catch (IllegalStateException expected) {
      // Refused before the old key is touched.
    }
    assertEquals(id, sim.otherDeviceCandidates(getJson()).getJSONObject(0).getString("credentialId"));
  }
}
