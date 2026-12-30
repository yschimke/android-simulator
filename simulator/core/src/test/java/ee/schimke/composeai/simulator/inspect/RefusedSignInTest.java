package ee.schimke.composeai.simulator.inspect;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.nio.charset.StandardCharsets;
import java.util.Base64;
import org.junit.Test;

public class RefusedSignInTest {

  /** As the built-in Firebase Auth emulator and Google's mint them. */
  static final String EMULATOR_TOKEN =
      base64("{\"alg\":\"none\",\"typ\":\"JWT\"}") + "." + base64("{\"sub\":\"u\"}") + ".";

  private static String base64(String text) {
    return Base64.getUrlEncoder()
        .withoutPadding()
        .encodeToString(text.getBytes(StandardCharsets.UTF_8));
  }

  @Test
  public void knowsTheSimulatorsTokensFromAnAppsOwn() {
    assertTrue(RefusedSignIn.simulated("Bearer " + EMULATOR_TOKEN));
    String rs256 = base64("{\"alg\":\"RS256\"}") + "." + base64("{\"sub\":\"u\"}") + ".";
    assertTrue(RefusedSignIn.simulated("bearer " + rs256 + "sim-sig"));
    // As Credential Manager's Google ID tokens end, and Google's simulated access token.
    assertTrue(RefusedSignIn.simulated("Bearer " + rs256 + base64("simulator-signature")));
    assertTrue(RefusedSignIn.simulated("Bearer ya29.simulator-access-token"));

    assertFalse(RefusedSignIn.simulated(null));
    assertFalse(RefusedSignIn.simulated("Basic dXNlcjpwYXNz"));
    assertFalse(RefusedSignIn.simulated("Bearer opaque"));
    assertFalse(RefusedSignIn.simulated("Bearer ya29.a0AfB"));
    assertFalse(RefusedSignIn.simulated("Bearer a.b."));
    assertFalse(RefusedSignIn.simulated("Bearer " + rs256 + "c2lnbmVk"));
  }

  @Test
  public void aLongReasonIsCutAndNoneIsLeftOut() {
    String cut = RefusedSignIn.message("GET", "https://a.example/b?key=1", 403, "x".repeat(1000));
    assertTrue(cut, cut.startsWith("GET https://a.example/b answered 403 "));
    assertTrue(cut, cut.endsWith("It said: " + "x".repeat(RefusedSignIn.MAX_REASON) + "…"));
    String none = RefusedSignIn.message("GET", "https://a.example/b", 401, null);
    assertEquals(-1, none.indexOf("It said"));
  }
}
