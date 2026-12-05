package ee.schimke.composeai.simulator.privacy;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.Base64;
import java.util.List;
import java.util.Locale;
import java.util.zip.GZIPOutputStream;
import org.json.JSONObject;
import org.junit.Test;

public class PrivacyCanariesTest {

  @Test
  public void detectsRawUrlBase64AndHashedCanaries() {
    PrivacyCanaries canaries = PrivacyCanaries.defaults();

    // Raw advertising ID
    List<PrivacyCanaries.Match> rawAd =
        canaries.scanText("adid=" + PrivacyCanaries.DEFAULT_ADVERTISING_ID);
    assertEquals(1, rawAd.size());
    assertEquals("advertising_id", rawAd.get(0).canary().id());
    assertEquals("raw", rawAd.get(0).encoding());
    assertEquals("Device or other IDs", rawAd.get(0).canary().dataSafetyCategory());

    // URL-encoded email
    String urlEmail = "canary.user.7f3a9c%40privacy.sim.invalid";
    List<PrivacyCanaries.Match> urlMatch = canaries.scanText("https://ads.example/?e=" + urlEmail);
    assertEquals(1, urlMatch.size());
    assertEquals("email", urlMatch.get(0).canary().id());
    assertEquals("url", urlMatch.get(0).encoding());

    // Base64-encoded clipboard
    String b64Clip =
        Base64.getEncoder()
            .encodeToString(PrivacyCanaries.DEFAULT_CLIPBOARD.getBytes(StandardCharsets.UTF_8));
    List<PrivacyCanaries.Match> b64Match = canaries.scanText("{\"clip\":\"" + b64Clip + "\"}");
    assertEquals(1, b64Match.size());
    assertEquals("clipboard", b64Match.get(0).canary().id());
    assertEquals("base64", b64Match.get(0).encoding());

    // SHA-256 of normalized email (as ad SDKs send it)
    String sha256Email =
        PrivacyCanaries.hash("SHA-256", PrivacyCanaries.DEFAULT_EMAIL.toLowerCase(Locale.ROOT));
    List<PrivacyCanaries.Match> hashMatch =
        canaries.scanText("{\"em\":\"" + sha256Email.toUpperCase(Locale.ROOT) + "\"}");
    assertEquals(1, hashMatch.size());
    assertEquals("email", hashMatch.get(0).canary().id());
    assertEquals("sha256", hashMatch.get(0).encoding());
  }

  @Test
  public void detectsRoundedLocationDigitsPhoneAndGzipBody() throws Exception {
    PrivacyCanaries canaries = PrivacyCanaries.defaults();

    List<PrivacyCanaries.Match> loc = canaries.scanText("lat=37.4220&lon=-122.0842");
    assertEquals(2, loc.size());
    assertTrue(loc.stream().anyMatch(m -> m.canary().id().equals("location_lat")));
    assertTrue(loc.stream().anyMatch(m -> m.canary().id().equals("location_lng")));

    List<PrivacyCanaries.Match> phone = canaries.scanText("tel=5550197392");
    assertEquals(1, phone.size());
    assertEquals("phone_number", phone.get(0).canary().id());

    // Gzipped request payload
    ByteArrayOutputStream baos = new ByteArrayOutputStream();
    try (GZIPOutputStream gz = new GZIPOutputStream(baos)) {
      gz.write(("{\"aid\":\"" + PrivacyCanaries.DEFAULT_ANDROID_ID + "\"}").getBytes(StandardCharsets.UTF_8));
    }
    List<PrivacyCanaries.Match> gzipped = canaries.scanBytes(baos.toByteArray(), "gzip");
    assertEquals(1, gzipped.size());
    assertEquals("android_id", gzipped.get(0).canary().id());
  }

  @Test
  public void ignoresUnrelatedTextAndSupportsJsonOverrides() throws Exception {
    PrivacyCanaries custom =
        PrivacyCanaries.fromJson(
            new JSONObject().put("email", "custom.canary@test.invalid"));
    assertEquals("custom.canary@test.invalid", custom.email);
    assertTrue(custom.scanText("GET /api/v1/health HTTP/1.1 200 OK").isEmpty());
    assertFalse(custom.scanText("user=custom.canary@test.invalid").isEmpty());
  }
}
