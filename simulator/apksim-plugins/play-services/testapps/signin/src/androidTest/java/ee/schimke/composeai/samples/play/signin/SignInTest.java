package ee.schimke.composeai.samples.play.signin;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import android.app.Instrumentation;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.ParcelFileDescriptor;
import androidx.credentials.ClearCredentialStateRequest;
import androidx.credentials.CreatePublicKeyCredentialRequest;
import androidx.credentials.CreateRestoreCredentialRequest;
import androidx.credentials.GetPasswordOption;
import androidx.credentials.GetPublicKeyCredentialOption;
import androidx.credentials.GetRestoreCredentialOption;
import androidx.test.ext.junit.runners.AndroidJUnit4;
import androidx.test.platform.app.InstrumentationRegistry;
import com.google.android.gms.auth.api.signin.GoogleSignIn;
import com.google.android.gms.common.GoogleApiAvailability;
import com.google.android.libraries.identity.googleid.GetSignInWithGoogleOption;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.security.KeyFactory;
import java.security.MessageDigest;
import java.security.PublicKey;
import java.security.Signature;
import java.security.interfaces.ECPublicKey;
import java.security.spec.X509EncodedKeySpec;
import java.util.Arrays;
import java.util.Base64;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.Before;
import org.junit.Test;
import org.junit.runner.RunWith;

/** For the account ada.lovelace@example.com (checks/signin.sh). */
@RunWith(AndroidJUnit4.class)
public class SignInTest {
  private static final String EMAIL = "ada.lovelace@example.com";
  private static final String TOKEN = "aud=" + MainActivity.CLIENT + " nonce=%s email=" + EMAIL;
  private MainActivity activity;

  @Before
  public void launch() {
    Instrumentation in = InstrumentationRegistry.getInstrumentation();
    assertEquals("accounts=[" + EMAIL + ", grace@example.com] choose=first signed-in=none", google(""));  // whatever a test before it did
    activity = (MainActivity) in.startActivitySync(
        new Intent(in.getTargetContext(), MainActivity.class).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
  }

  private static String google(String arguments) {
    try (var in = new ParcelFileDescriptor.AutoCloseInputStream(InstrumentationRegistry.getInstrumentation().getUiAutomation()
        .executeShellCommand("apksim google " + arguments))) {
      return new String(in.readAllBytes(), StandardCharsets.UTF_8).trim();
    } catch (IOException e) {
      throw new UncheckedIOException(e);
    }
  }

  private String after(Runnable action) throws InterruptedException {
    InstrumentationRegistry.getInstrumentation().runOnMainSync(action);
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 500 && activity.result == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertNotNull("no answer", activity.result);
    return activity.result;
  }

  @Test
  public void playServicesAreThere() {
    assertEquals(0, GoogleApiAvailability.getInstance().isGooglePlayServicesAvailable(activity));
  }

  @Test
  public void legacySignInRemembersTheAccount() throws Exception {
    assertEquals("failed 4", after(activity::silent));
    String signedIn = "legacy " + EMAIL + " Ada Lovelace id=true code=true " + TOKEN.formatted("none");
    // A test run doesn't open the app's own activities for a result yet, so the client's is opened here.
    InstrumentationRegistry.getInstrumentation().startActivitySync(
        activity.client().getSignInIntent().addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
    CountDownLatch never = new CountDownLatch(1);
    for (int i = 0; i < 500 && GoogleSignIn.getLastSignedInAccount(activity) == null; i++) never.await(10, TimeUnit.MILLISECONDS);
    assertEquals(EMAIL, GoogleSignIn.getLastSignedInAccount(activity).getEmail());
    assertEquals(signedIn, after(activity::silent));
    assertEquals("signed out, last null", after(activity::signOut));
    assertEquals("failed 4", after(activity::silent));
  }

  @Test
  public void oneTapOffersAuthorizedAccounts() throws Exception {
    assertEquals("failed 16", after(() -> activity.oneTap(true)));
    String tapped = "one tap " + EMAIL + " Ada Lovelace " + TOKEN.formatted("n1");
    assertEquals(tapped, after(() -> activity.oneTap(false)));
    assertEquals(tapped, after(() -> activity.oneTap(true)));
  }

  @Test
  public void theCommandChoosesTheAccount() throws Exception {
    google("choose grace@example.com");
    assertTrue(after(() -> activity.oneTap(false)).startsWith("one tap grace@example.com "));
    assertTrue(google("").endsWith("signed-in=grace@example.com"));
    google("accounts " + EMAIL);
    assertTrue(google("").endsWith("signed-in=none"));
    assertEquals("failed 16", after(() -> activity.oneTap(false)));  // Grace is not offered
    google("choose cancel");
    assertEquals("failed 16", after(() -> activity.oneTap(false)));
    google("choose first");
    assertTrue(after(() -> activity.oneTap(false)).startsWith("one tap " + EMAIL));
  }

  @Test
  public void googleButton() throws Exception {
    assertEquals("one tap " + EMAIL + " Ada Lovelace " + TOKEN.formatted("n2"), after(activity::googleButton));
  }

  @Test
  public void authorization() throws Exception {
    assertEquals("authorized token=true code=true asks=false [https://www.googleapis.com/auth/drive.appdata]",
        after(activity::authorize));
    assertTrue(after(() -> activity.authorize("grace@example.com")).startsWith("authorized "));
    assertEquals("failed 16", after(() -> activity.authorize("nobody@example.com")));
  }

  @Test
  public void credentialManagerGivesGoogleTokens() throws Exception {
    assertEquals("failed NoCredentialException", after(() -> activity.credential(MainActivity.googleId(true))));
    String given = "credential " + EMAIL + " Ada Lovelace ";
    assertEquals(given + TOKEN.formatted("n3"), after(() -> activity.credential(
        new GetSignInWithGoogleOption.Builder(MainActivity.CLIENT).setNonce("n3").build())));
    assertEquals(given + TOKEN.formatted("n4"), after(() -> activity.credential(MainActivity.googleId(true))));
    assertEquals(given + TOKEN.formatted("n4"), after(() -> activity.prepared(MainActivity.googleId(true))));
    assertEquals("cleared", after(activity::clearState));
  }

  @Test
  public void savedPasswordsComeBack() throws Exception {
    assertEquals("failed NoCredentialException", after(() -> activity.credential(new GetPasswordOption())));
    assertTrue(after(() -> activity.createPassword("grace", "cobol")).startsWith("created "));
    assertEquals("password grace/cobol", after(() -> activity.credential(new GetPasswordOption())));
    assertTrue(after(() -> activity.createPassword("cancel", "cobol")).startsWith("created "));
    google("choose cancel");  // and not the one of that name
    assertTrue(after(() -> activity.credential(new GetPasswordOption())).contains("Cancel"));
  }

  /** As a server does it: the key from the registration verifies what the sign-in brings. */
  @Test
  public void aPasskeySignsIn() throws Exception {
    assertEquals("failed GetCredentialCancellationException", after(() -> passkey("[]")));
    JSONObject made = answer("registered ", () -> register("bXktdXNlcg"));
    JSONObject registered = made.getJSONObject("response");
    PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(bytes(registered, "publicKey")));
    assertEquals("{\"credProps\":{\"rk\":true}}", made.getString("clientExtensionResults"));
    byte[] data = bytes(registered, "authenticatorData");
    assertEquals(0x5d, data[32]);
    assertArrayEquals(Base64.getUrlDecoder().decode(made.getString("id")), Arrays.copyOfRange(data, 55, 71));
    byte[] attestation = bytes(registered, "attestationObject");  // ends with the data, whose end is the key
    assertArrayEquals(data, Arrays.copyOfRange(attestation, attestation.length - data.length, attestation.length));
    assertArrayEquals(new byte[] {0x58, (byte) data.length}, Arrays.copyOfRange(attestation, attestation.length - data.length - 2, attestation.length - data.length));
    byte[] y = ((ECPublicKey) key).getW().getAffineY().toByteArray();
    assertEquals(y[y.length - 1], data[data.length - 1]);

    JSONObject signed = answer("signed ", () -> passkey("[]")).getJSONObject("response");
    JSONObject client = new JSONObject(new String(bytes(signed, "clientDataJSON")));
    assertEquals("webauthn.get c2lnbg", client.getString("type") + " " + client.getString("challenge"));
    byte[] certificate = activity.getPackageManager().getPackageInfo(activity.getPackageName(), PackageManager.GET_SIGNING_CERTIFICATES)
        .signingInfo.getApkContentsSigners()[0].toByteArray();
    assertEquals("android:apk-key-hash:" + Base64.getUrlEncoder().withoutPadding().encodeToString(sha256(certificate)), client.getString("origin"));
    assertEquals("bXktdXNlcg", signed.getString("userHandle"));
    Signature signature = Signature.getInstance("SHA256withECDSA");
    signature.initVerify(key);
    signature.update(bytes(signed, "authenticatorData"));
    signature.update(sha256(bytes(signed, "clientDataJSON")));
    assertTrue(signature.verify(bytes(signed, "signature")));

    String id = "[{\"type\": \"public-key\", \"id\": \"" + made.getString("id") + "\"}]";
    assertEquals(made.getString("id"), answer("signed ", () -> passkey(id)).getString("id"));
    assertEquals("failed GetPublicKeyCredentialDomException", after(() -> passkey(id.replace("\"id\": \"", "\"id\": \"A"))));
    String again = MainActivity.registration("b3RoZXI").replaceFirst("\\{", "{\"excludeCredentials\": " + id + ",");
    assertEquals("failed InvalidStateError", after(() -> activity.create(new CreatePublicKeyCredentialRequest(again))));
    String rsa = MainActivity.registration("b3RoZXI").replace("-7", "-257");
    assertEquals("failed NotSupportedError", after(() -> activity.create(new CreatePublicKeyCredentialRequest(rsa))));
  }

  @Test
  public void passkeysAreTheAccounts() throws Exception {
    answer("registered ", () -> register("bXktdXNlcg"));
    answer("registered ", () -> register("bXktdXNlcg"));  // instead of the first
    assertEquals(1, google("passkeys").split("@example.com id=", -1).length - 1);
    google("accounts grace@example.com");
    assertEquals("passkeys=[]", google("passkeys"));
    assertEquals("failed GetCredentialCancellationException", after(() -> passkey("[]")));
    assertTrue(google("passkeys add example.com hopper Z3JhY2U").startsWith("ok hopper@example.com id="));
    assertEquals("Z3JhY2U", answer("signed ", () -> passkey("[]")).getJSONObject("response").getString("userHandle"));
    assertTrue(google("passkeys add example.com lovelace YWRh").startsWith("ok "));
    assertEquals("Z3JhY2U", answer("signed ", () -> passkey("[]")).getJSONObject("response").getString("userHandle"));  // the older
    google("choose lovelace");
    assertEquals("YWRh", answer("signed ", () -> passkey("[]")).getJSONObject("response").getString("userHandle"));
    google("choose cancel");
    assertEquals("failed CreateCredentialCancellationException", after(() -> register("bXktdXNlcg")));
    assertEquals("failed GetCredentialCancellationException", after(() -> passkey("[]")));
    google("choose first");
    assertEquals("ok", google("passkeys clear"));
    assertEquals("passkeys=[]", google("passkeys"));
    google("accounts none");
    assertEquals("failed NotAllowedError", after(() -> register("bXktdXNlcg")));
  }

  /** The key an app leaves for the next phone, where nobody is asked. */
  @Test
  public void aRestoreKeyMoves() throws Exception {
    assertEquals("failed NoCredentialException", after(() -> restore("")));
    String blob = "\"extensions\": {\"largeBlob\": %s}, ";
    JSONObject left = answer("left ", () -> leave(blob.formatted("{}")));
    assertEquals("{\"largeBlob\":{\"supported\":true}}", left.getString("clientExtensionResults"));
    PublicKey key = KeyFactory.getInstance("EC").generatePublic(new X509EncodedKeySpec(bytes(left.getJSONObject("response"), "publicKey")));
    assertEquals("{\"largeBlob\":{\"written\":true}}",
        answer("restored ", () -> restore(blob.formatted("{\"write\": \"dG9rZW4\"}"))).getString("clientExtensionResults"));

    String moved = google("restore-key export");
    assertEquals("cleared", after(() -> activity.clearState(ClearCredentialStateRequest.TYPE_CLEAR_RESTORE_CREDENTIAL)));
    assertEquals("failed NoCredentialException", after(() -> restore("")));
    assertEquals("ok", google("restore-key import " + moved));

    JSONObject restored = answer("restored ", () -> restore(blob.formatted("{\"read\": true}")));
    assertEquals("dG9rZW4", restored.getJSONObject("clientExtensionResults").getJSONObject("largeBlob").getString("blob"));
    JSONObject signed = restored.getJSONObject("response");
    assertEquals("bXktdXNlcg", signed.getString("userHandle"));
    assertEquals(0x09, bytes(signed, "authenticatorData")[32]);
    Signature signature = Signature.getInstance("SHA256withECDSA");
    signature.initVerify(key);
    signature.update(bytes(signed, "authenticatorData"));
    signature.update(sha256(bytes(signed, "clientDataJSON")));
    assertTrue(signature.verify(bytes(signed, "signature")));
    assertEquals("failed CreateRestoreCredentialDomException", after(() -> leave(blob.formatted("{\"read\": true}"))));
    assertEquals("failed GetCredentialUnknownException", after(() -> restore(blob.formatted("{\"write\": 1}"))));
    assertEquals("failed GetCredentialUnknownException", after(() -> activity.credential(new GetRestoreCredentialOption(
        MainActivity.signIn("[{}, {}]").replaceFirst("\\{", "{" + blob.formatted("{\"write\": \"AA\"}"))))));
    assertTrue(google("restore-key").endsWith("rp-id=example.com user-id=bXktdXNlcg blob=5"));
  }

  private void leave(String more) {
    String request = MainActivity.registration("bXktdXNlcg").replaceFirst("\"extensions.*true}", "\"timeout\": 1").replaceFirst("\\{", "{" + more);
    activity.create(new CreateRestoreCredentialRequest(request, true));
  }

  private void restore(String more) {
    activity.credential(new GetRestoreCredentialOption(MainActivity.signIn("[]").replaceFirst("\\{", "{" + more)));
  }

  private void register(String userId) {
    activity.create(new CreatePublicKeyCredentialRequest(MainActivity.registration(userId)));
  }

  private void passkey(String allowed) {
    activity.credential(new GetPublicKeyCredentialOption(MainActivity.signIn(allowed)));
  }

  private JSONObject answer(String kind, Runnable action) throws Exception {
    String said = after(action);
    assertTrue(said, said.startsWith(kind));
    return new JSONObject(said.substring(kind.length()));
  }

  private static byte[] bytes(JSONObject from, String name) throws Exception {
    return Base64.getUrlDecoder().decode(from.getString(name));
  }

  private static byte[] sha256(byte[] bytes) throws Exception {
    return MessageDigest.getInstance("SHA-256").digest(bytes);
  }

  @Test
  public void identitySavesPasswords() throws Exception {
    assertEquals("saved true", after(activity::savePassword));
    assertEquals("password ada/engine", after(() -> activity.credential(new GetPasswordOption())));
  }
}
