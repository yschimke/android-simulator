package ee.schimke.composeai.simulator;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.app.Application;
import android.app.KeyguardManager;
import android.credentials.CreateCredentialException;
import android.credentials.CreateCredentialRequest;
import android.credentials.CreateCredentialResponse;
import android.credentials.CredentialManager;
import android.credentials.CredentialOption;
import android.credentials.GetCredentialException;
import android.credentials.GetCredentialRequest;
import android.credentials.GetCredentialResponse;
import android.os.Bundle;
import android.os.CancellationSignal;
import android.os.OutcomeReceiver;
import ee.schimke.composeai.simulator.shadows.SimulatorShadowCredentialManager;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.robolectric.junit.jupiter.RobolectricExtension;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Config;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.shadows.ShadowKeyguardManager;
import org.robolectric.shadows.ShadowLooper;

/**
 * Credential Manager's passkey flow, as Google Password Manager runs it on a phone with Play
 * services 26.48.32: the sheet, asset links, the screen lock, then the key, with the errors that
 * phone gives. The provider here is a fake; {@code GpmPasskeysTest} checks the keys themselves.
 */
@ExtendWith(RobolectricExtension.class)
@Config(sdk = 35, shadows = SimulatorShadowCredentialManager.class)
public class CredentialsPasskeyTest {

  private final List<JSONObject> events = new ArrayList<>();
  private final FakePasskeys provider = new FakePasskeys();
  private CredentialManager cm;

  static final class FakePasskeys implements Credentials.Passkeys {
    String verifyProblem;
    boolean excluded;
    JSONArray keys = new JSONArray();
    String registeredFor;
    String account = "simulator@example.com";
    String failure;
    boolean reset;
    boolean otherDevice;
    JSONArray otherDeviceKeys = new JSONArray();
    String registeredOnOtherDevice;
    boolean otherDeviceExcluded;
    /** When set, the candidates of each request JSON: the request's challenge picks them. */
    java.util.function.Function<String, JSONArray> candidatesFor;

    @Override
    public String account() {
      return account;
    }

    @Override
    public String failure() {
      return failure;
    }

    @Override
    public void reset() {
      reset = true;
      failure = null;
    }

    @Override
    public boolean otherDevice() {
      return otherDevice;
    }

    @Override
    public JSONArray otherDeviceCandidates(String requestJson) {
      return otherDeviceKeys;
    }

    @Override
    public String registerOnOtherDevice(String pkg, String requestJson) {
      registeredOnOtherDevice = pkg;
      return "{\"id\":\"phone\"}";
    }

    @Override
    public String otherDeviceAssertion(String pkg, String credentialId, String requestJson) {
      return "{\"id\":\"" + credentialId + "\",\"authenticatorAttachment\":\"cross-platform\"}";
    }

    @Override
    public String verify(String pkg, String rpId) {
      return verifyProblem;
    }

    @Override
    public boolean excluded(String requestJson) {
      return excluded;
    }

    @Override
    public String register(String pkg, String requestJson) {
      registeredFor = pkg;
      return "{\"id\":\"new\"}";
    }

    @Override
    public JSONArray candidates(String requestJson) {
      return candidatesFor != null ? candidatesFor.apply(requestJson) : keys;
    }

    @Override
    public String assertion(String pkg, String credentialId, String requestJson) {
      if (candidatesFor != null) {
        return "{\"id\":\"" + credentialId + "\",\"for\":" + JSONObject.quote(requestJson) + "}";
      }
      return "{\"id\":\"" + credentialId + "\"}";
    }

    @Override
    public boolean otherDeviceExcluded(String requestJson) {
      return otherDeviceExcluded;
    }
  }

  @BeforeEach
  public void setUp() throws Exception {
    Protocol protocol = Protocol.create();
    protocol.addListener(events::add);
    Credentials.protocol = protocol;
    Credentials.passkeys = provider;
    Credentials.checks = Runnable::run;
    Credentials.command(new JSONObject().put("policy", "auto").put("forget", true));
    Application app = RuntimeEnvironment.getApplication();
    cm = app.getSystemService(CredentialManager.class);
    secure(true);
  }

  @AfterEach
  public void tearDown() throws Exception {
    // Nothing left waiting for the next test's answers.
    while (Credentials.command(new JSONObject()).getJSONArray("waiting").length() > 0) {
      Credentials.command(new JSONObject().put("answer", "cancel"));
    }
    ShadowLooper.idleMainLooper();
    Credentials.command(new JSONObject().put("policy", "auto").put("forget", true));
    Credentials.protocol = null;
    Credentials.passkeys = null;
  }

  private void secure(boolean secure) {
    ShadowKeyguardManager keyguard =
        Shadow.extract(RuntimeEnvironment.getApplication().getSystemService(KeyguardManager.class));
    keyguard.setIsDeviceSecure(secure);
  }

  private static final String CREATE_JSON =
      "{\"challenge\":\"Yw\",\"rp\":{\"id\":\"sim.coo.ee\",\"name\":\"Sim\"},"
          + "\"user\":{\"id\":\"YQ\",\"name\":\"alice@sim.coo.ee\",\"displayName\":\"Alice\"}}";
  private static final String GET_JSON = "{\"challenge\":\"Zw\",\"rpId\":\"sim.coo.ee\"}";

  private static final class Result<T, E> {
    final AtomicReference<T> value = new AtomicReference<>();
    final AtomicReference<E> error = new AtomicReference<>();
  }

  private Result<CreateCredentialResponse, CreateCredentialException> create(String type, String json) {
    return create(type, json, new CancellationSignal());
  }

  private Result<CreateCredentialResponse, CreateCredentialException> create(
      String type, String json, CancellationSignal signal) {
    Bundle data = new Bundle();
    data.putString("androidx.credentials.BUNDLE_KEY_REQUEST_JSON", json);
    Result<CreateCredentialResponse, CreateCredentialException> result = new Result<>();
    cm.createCredential(
        RuntimeEnvironment.getApplication(),
        new CreateCredentialRequest.Builder(type, data, new Bundle()).build(),
        signal,
        Runnable::run,
        new OutcomeReceiver<>() {
          @Override
          public void onResult(CreateCredentialResponse response) {
            result.value.set(response);
          }

          @Override
          public void onError(CreateCredentialException e) {
            result.error.set(e);
          }
        });
    ShadowLooper.idleMainLooper();
    return result;
  }

  private Result<GetCredentialResponse, GetCredentialException> get(String json, boolean passwords) {
    return get(new String[] {json}, passwords);
  }

  private Result<GetCredentialResponse, GetCredentialException> get(String[] jsons, boolean passwords) {
    GetCredentialRequest.Builder request = new GetCredentialRequest.Builder(new Bundle());
    for (String json : jsons) {
      Bundle data = new Bundle();
      data.putString("androidx.credentials.BUNDLE_KEY_REQUEST_JSON", json);
      request.addCredentialOption(
          new CredentialOption.Builder(Credentials.PUBLIC_KEY, data, new Bundle()).build());
    }
    if (passwords) {
      request.addCredentialOption(
          new CredentialOption.Builder(Credentials.PASSWORD, new Bundle(), new Bundle()).build());
    }
    Result<GetCredentialResponse, GetCredentialException> result = new Result<>();
    cm.getCredential(
        RuntimeEnvironment.getApplication(),
        request.build(),
        new CancellationSignal(),
        Runnable::run,
        new OutcomeReceiver<>() {
          @Override
          public void onResult(GetCredentialResponse response) {
            result.value.set(response);
          }

          @Override
          public void onError(GetCredentialException e) {
            result.error.set(e);
          }
        });
    ShadowLooper.idleMainLooper();
    return result;
  }

  private JSONObject lastSheet() {
    for (int i = events.size() - 1; i >= 0; i--) {
      JSONObject sheet = events.get(i).optJSONObject("sheet");
      if (sheet != null) return sheet;
    }
    return null;
  }

  @Test
  public void aCreateShowsTheSheetThenSavesThePasskey() {
    Result<CreateCredentialResponse, CreateCredentialException> result =
        create(Credentials.PUBLIC_KEY, CREATE_JSON);
    assertNull(result.error.get());
    assertEquals(
        "{\"id\":\"new\"}",
        result.value.get().getData().getString("androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON"));
    assertEquals(RuntimeEnvironment.getApplication().getPackageName(), provider.registeredFor);
    JSONObject sheet = lastSheet();
    assertEquals("createPasskey", sheet.optString("sheet"));
    assertTrue(sheet.optString("title").startsWith("Create passkey to sign in to "));
    assertEquals("Alice", sheet.optString("displayName"));
    assertEquals("alice@sim.coo.ee", sheet.optString("userName"));
    assertEquals("simulator@example.com", sheet.optString("account"));
  }

  @Test
  public void anUnverifiedRpIdCannotBeValidated() {
    provider.verifyProblem = "package-not-listed";
    CreateCredentialException error = create(Credentials.PUBLIC_KEY, CREATE_JSON).error.get();
    assertEquals(Credentials.CREATE_DOM + "TYPE_DATA_ERROR", error.getType());
    assertEquals("RP ID cannot be validated.", error.getMessage());
  }

  @Test
  public void noScreenLockIsAConstraintError() {
    secure(false);
    CreateCredentialException error = create(Credentials.PUBLIC_KEY, CREATE_JSON).error.get();
    assertEquals(Credentials.CREATE_DOM + "TYPE_CONSTRAINT_ERROR", error.getType());
    assertEquals("Screen lock is missing.", error.getMessage());
    assertEquals("setUpScreenLock", lastSheet().optString("sheet"));
  }

  @Test
  public void anExcludedCredentialIsAnInvalidStateError() {
    provider.excluded = true;
    CreateCredentialException error = create(Credentials.PUBLIC_KEY, CREATE_JSON).error.get();
    assertEquals(Credentials.CREATE_DOM + "TYPE_INVALID_STATE_ERROR", error.getType());
    assertEquals("One of the excluded credentials exists on the local device.", error.getMessage());
  }

  @Test
  public void aGetReturnsTheFirstPasskeyAfterTheScreenLock() throws Exception {
    provider.keys.put(
        new JSONObject().put("credentialId", "k1").put("userName", "alice").put("displayName", "Alice"));
    Result<GetCredentialResponse, GetCredentialException> result = get(GET_JSON, false);
    assertNull(result.error.get());
    assertEquals(Credentials.PUBLIC_KEY, result.value.get().getCredential().getType());
    assertEquals(
        "{\"id\":\"k1\"}",
        result
            .value
            .get()
            .getCredential()
            .getData()
            .getString("androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON"));
    assertEquals("useCredential", lastSheet().optString("sheet"));
  }

  @Test
  public void aGetWithNothingToOfferIsCancelledOnItsSheet() {
    GetCredentialException error = get(GET_JSON, false).error.get();
    assertEquals(GetCredentialException.TYPE_USER_CANCELED, error.getType());
    assertEquals("User cancelled the selector", error.getMessage());
    assertEquals("noCredentials", lastSheet().optString("sheet"));
  }

  @Test
  public void allowCredentialsNamingNoSavedKeyIsNotAllowed() {
    GetCredentialException error =
        get("{\"challenge\":\"Zw\",\"rpId\":\"sim.coo.ee\",\"allowCredentials\":[{\"type\":\"public-key\",\"id\":\"AA\"}]}", false)
            .error
            .get();
    assertEquals(Credentials.GET_DOM + "TYPE_NOT_ALLOWED_ERROR", error.getType());
    assertEquals("User canceled the request", error.getMessage());
    assertEquals("chooseDevice", lastSheet().optString("sheet"));
  }

  @Test
  public void anUnverifiedRpIdOffersNoPasskeys() throws Exception {
    provider.keys.put(new JSONObject().put("credentialId", "k1"));
    provider.verifyProblem = "package-not-listed";
    assertEquals(GetCredentialException.TYPE_USER_CANCELED, get(GET_JSON, false).error.get().getType());
  }

  @Test
  public void passkeysAndPasswordsShareOneSheet() throws Exception {
    Credentials.command(
        new JSONObject().put("save", new JSONObject().put("id", "probe-user").put("password", "pw")));
    provider.keys.put(new JSONObject().put("credentialId", "k1").put("displayName", "Alice"));
    Credentials.command(new JSONObject().put("policy", "ask"));
    Result<GetCredentialResponse, GetCredentialException> result = get(GET_JSON, true);
    JSONObject sheet = lastSheet();
    assertEquals("chooseAccount", sheet.optString("sheet"));
    assertTrue(sheet.optString("title").startsWith("Choose an account for "));
    JSONArray entries = sheet.optJSONArray("entries");
    assertEquals("passkey", entries.optJSONObject(0).optString("kind"));
    assertEquals("password", entries.optJSONObject(1).optString("kind"));

    Credentials.command(new JSONObject().put("answer", new JSONObject().put("id", "probe-user")));
    ShadowLooper.idleMainLooper();
    assertNotNull(result.value.get());
    assertEquals(Credentials.PASSWORD, result.value.get().getCredential().getType());
  }

  @Test
  public void aCreateTheAppCancelsWhileAssetLinksAreCheckedSavesNothing() {
    List<Runnable> checks = new ArrayList<>();
    Credentials.checks = checks::add;
    CancellationSignal signal = new CancellationSignal();
    Result<CreateCredentialResponse, CreateCredentialException> result =
        create(Credentials.PUBLIC_KEY, CREATE_JSON, signal);
    assertEquals("the asset-links check is pending", 1, checks.size());
    signal.cancel();
    checks.get(0).run();
    ShadowLooper.idleMainLooper();
    assertNull("No key saved", provider.registeredFor);
    assertNull(result.value.get());
    assertNull(result.error.get());
  }

  @Test
  public void askWaitsOnTheCreateSheetAndCancelIsTheSelectors() throws Exception {
    Credentials.command(new JSONObject().put("policy", "ask"));
    Result<CreateCredentialResponse, CreateCredentialException> result =
        create(Credentials.PUBLIC_KEY, CREATE_JSON);
    assertNull(result.value.get());
    assertNull(result.error.get());
    Credentials.command(new JSONObject().put("answer", "cancel"));
    ShadowLooper.idleMainLooper();
    assertEquals(CreateCredentialException.TYPE_USER_CANCELED, result.error.get().getType());
    assertEquals("User cancelled the selector", result.error.get().getMessage());

    Result<CreateCredentialResponse, CreateCredentialException> again =
        create(Credentials.PUBLIC_KEY, CREATE_JSON);
    Credentials.command(new JSONObject().put("answer", "continue"));
    ShadowLooper.idleMainLooper();
    assertNotNull(again.value.get());
  }

  private static String registration(Result<CreateCredentialResponse, CreateCredentialException> result) {
    assertNull(result.error.get());
    return result.value.get().getData().getString("androidx.credentials.BUNDLE_KEY_REGISTRATION_RESPONSE_JSON");
  }

  private static String authentication(Result<GetCredentialResponse, GetCredentialException> result) {
    assertNull(result.error.get());
    return result
        .value
        .get()
        .getCredential()
        .getData()
        .getString("androidx.credentials.BUNDLE_KEY_AUTHENTICATION_RESPONSE_JSON");
  }

  @Test
  public void aTimeoutIsGooglePasswordManagersOwnError() {
    provider.failure = "timeout";
    CreateCredentialException error = create(Credentials.PUBLIC_KEY, CREATE_JSON).error.get();
    assertEquals("Google Password Manager", error.getType());
    assertEquals("[15] Flow has timed out.", error.getMessage());
  }

  @Test
  public void lockedPasskeysShowTheResetScreen() throws Exception {
    provider.failure = "locked";
    CreateCredentialException error = create(Credentials.PUBLIC_KEY, CREATE_JSON).error.get();
    assertEquals("[15] Flow has timed out.", error.getMessage());
    assertEquals("passkeysLocked", lastSheet().optString("sheet"));

    Credentials.command(new JSONObject().put("policy", "ask"));
    Result<CreateCredentialResponse, CreateCredentialException> result =
        create(Credentials.PUBLIC_KEY, CREATE_JSON);
    Credentials.command(new JSONObject().put("answer", "continue"));
    ShadowLooper.idleMainLooper();
    assertEquals("passkeysLocked", lastSheet().optString("sheet"));
    Credentials.command(new JSONObject().put("answer", "reset"));
    ShadowLooper.idleMainLooper();
    assertTrue("Reset passkeys", provider.reset);
    assertEquals("[15] Flow has timed out.", result.error.get().getMessage());
    assertEquals(
        "Unlocked: the next create saves", "{\"id\":\"new\"}",
        registration(createAnswering("continue")));
  }

  private Result<CreateCredentialResponse, CreateCredentialException> createAnswering(String answer)
      throws Exception {
    Result<CreateCredentialResponse, CreateCredentialException> result =
        create(Credentials.PUBLIC_KEY, CREATE_JSON);
    Credentials.command(new JSONObject().put("answer", answer));
    ShadowLooper.idleMainLooper();
    return result;
  }

  @Test
  public void signedOutACreateCanOnlyGoToAnotherDevice() {
    provider.account = null;
    CreateCredentialException error = create(Credentials.PUBLIC_KEY, CREATE_JSON).error.get();
    assertEquals(Credentials.CREATE_DOM + "TYPE_NOT_ALLOWED_ERROR", error.getType());
    assertEquals("User canceled the request", error.getMessage());
    assertEquals("qrCode", lastSheet().optString("sheet"));
    assertTrue(lastSheet().optString("uri").startsWith("FIDO:/"));

    provider.otherDevice = true;
    assertEquals("{\"id\":\"phone\"}", registration(create(Credentials.PUBLIC_KEY, CREATE_JSON)));
    assertNull("Nothing saved here", provider.registeredFor);
    assertNotNull(provider.registeredOnOtherDevice);
  }

  @Test
  public void aPhoneNearbySignsInThroughTheQrCode() throws Exception {
    provider.otherDevice = true;
    provider.otherDeviceKeys.put(new JSONObject().put("credentialId", "p1"));
    assertTrue(authentication(get(GET_JSON, false)).contains("cross-platform"));
    assertEquals("qrCode", lastSheet().optString("sheet"));
  }

  @Test
  public void askControlsTheQrCode() throws Exception {
    provider.otherDeviceKeys.put(new JSONObject().put("credentialId", "p1"));
    Credentials.command(new JSONObject().put("policy", "ask"));
    Result<GetCredentialResponse, GetCredentialException> result = get(GET_JSON, false);
    assertEquals("noCredentials", lastSheet().optString("sheet"));
    Credentials.command(new JSONObject().put("answer", "anotherDevice"));
    ShadowLooper.idleMainLooper();
    assertEquals("qrCode", lastSheet().optString("sheet"));
    assertEquals(false, lastSheet().optBoolean("otherDevice"));
    try {
      Credentials.command(new JSONObject().put("answer", "scanned"));
      throw new AssertionError("no phone nearby");
    } catch (IllegalArgumentException expected) {
      // The QR code waits on: nothing can scan it.
    }
    provider.otherDevice = true;
    Credentials.command(new JSONObject().put("answer", new JSONObject().put("credentialId", "p1")));
    ShadowLooper.idleMainLooper();
    assertEquals("{\"id\":\"p1\",\"authenticatorAttachment\":\"cross-platform\"}", authentication(result));
  }

  @Test
  public void saveAnotherWayListsTheProvidersAndAnotherDevice() throws Exception {
    provider.otherDevice = true;
    Credentials.command(new JSONObject().put("policy", "ask"));
    Result<CreateCredentialResponse, CreateCredentialException> result =
        create(Credentials.PUBLIC_KEY, CREATE_JSON);
    Credentials.command(new JSONObject().put("answer", "saveAnotherWay"));
    ShadowLooper.idleMainLooper();
    JSONObject sheet = lastSheet();
    assertEquals("saveTo", sheet.optString("sheet"));
    assertEquals("gpm", sheet.optJSONArray("entries").optJSONObject(0).optString("provider"));
    assertEquals("anotherDevice", sheet.optJSONArray("entries").optJSONObject(1).optString("provider"));
    Credentials.command(new JSONObject().put("answer", new JSONObject().put("provider", "anotherDevice")));
    ShadowLooper.idleMainLooper();
    assertEquals("Asset links checked, then the QR code", "qrCode", lastSheet().optString("sheet"));
    Credentials.command(new JSONObject().put("answer", "scanned"));
    ShadowLooper.idleMainLooper();
    assertEquals("{\"id\":\"phone\"}", registration(result));
  }

  @Test
  public void cancellingTheQrCodeIsNotAllowed() throws Exception {
    Credentials.command(new JSONObject().put("policy", "ask"));
    Result<GetCredentialResponse, GetCredentialException> result = get(GET_JSON, false);
    Credentials.command(new JSONObject().put("answer", "anotherDevice"));
    Credentials.command(new JSONObject().put("answer", "cancel"));
    ShadowLooper.idleMainLooper();
    assertEquals(Credentials.GET_DOM + "TYPE_NOT_ALLOWED_ERROR", result.error.get().getType());
  }

  @Test
  public void aCreateWithoutEs256IsNotSupported() {
    String rsaOnly =
        "{\"challenge\":\"Yw\",\"rp\":{\"id\":\"sim.coo.ee\"},\"user\":{\"id\":\"YQ\",\"name\":\"a\"},"
            + "\"pubKeyCredParams\":[{\"type\":\"public-key\",\"alg\":-257}]}";
    CreateCredentialException error = create(Credentials.PUBLIC_KEY, rsaOnly).error.get();
    assertEquals(Credentials.CREATE_DOM + "TYPE_NOT_SUPPORTED_ERROR", error.getType());
    assertEquals("None of the algorithms are supported to generate keys", error.getMessage());
    assertNull("Nothing saved or replaced", provider.registeredFor);
  }

  @Test
  public void everyPasskeyOptionIsSearchedAndSignsWithItsOwnRequest() throws Exception {
    String first = "{\"challenge\":\"b25l\",\"rpId\":\"sim.coo.ee\",\"allowCredentials\":[{\"type\":\"public-key\",\"id\":\"AA\"}]}";
    String second = "{\"challenge\":\"dHdv\",\"rpId\":\"sim.coo.ee\"}";
    provider.candidatesFor =
        json -> {
          JSONArray out = new JSONArray();
          if (json.contains("dHdv")) {
            try {
              out.put(new JSONObject().put("credentialId", "k2"));
            } catch (Exception e) {
              throw new IllegalStateException(e);
            }
          }
          return out;
        };
    JSONObject response = new JSONObject(authentication(get(new String[] {first, second}, false)));
    assertEquals("k2", response.getString("id"));
    assertEquals("The second option's challenge", second, response.getString("for"));
  }

  @Test
  public void theQrCodeNeedsAVerifiedRpIdToo() throws Exception {
    provider.verifyProblem = "package-not-listed";
    provider.otherDevice = true;
    provider.otherDeviceKeys.put(new JSONObject().put("credentialId", "p1"));
    GetCredentialException error = get(GET_JSON, false).error.get();
    assertEquals("No fallback to the phone", GetCredentialException.TYPE_USER_CANCELED, error.getType());

    provider.account = null;
    CreateCredentialException created = create(Credentials.PUBLIC_KEY, CREATE_JSON).error.get();
    assertEquals(Credentials.CREATE_DOM + "TYPE_DATA_ERROR", created.getType());
    assertNull(provider.registeredOnOtherDevice);
  }

  @Test
  public void anExcludedKeyOnTheNearbyPhoneIsAnInvalidStateError() {
    provider.account = null;
    provider.otherDevice = true;
    provider.otherDeviceExcluded = true;
    CreateCredentialException error = create(Credentials.PUBLIC_KEY, CREATE_JSON).error.get();
    assertEquals(Credentials.CREATE_DOM + "TYPE_INVALID_STATE_ERROR", error.getType());
    assertNull("Not replaced", provider.registeredOnOtherDevice);
  }

  @Test
  public void aGetWithoutAScreenLockIsAConstraintError() throws Exception {
    secure(false);
    provider.keys.put(new JSONObject().put("credentialId", "k1"));
    GetCredentialException error = get(GET_JSON, false).error.get();
    assertEquals(Credentials.GET_DOM + "TYPE_CONSTRAINT_ERROR", error.getType());
    assertEquals("Screen lock is missing.", error.getMessage());
    assertEquals("setUpScreenLock", lastSheet().optString("sheet"));
  }

  @Test
  public void severalPasskeysAloneAreChooseASavedPasskey() throws Exception {
    provider.keys.put(new JSONObject().put("credentialId", "k1"));
    provider.keys.put(new JSONObject().put("credentialId", "k2"));
    Credentials.command(new JSONObject().put("policy", "ask"));
    get(GET_JSON, false);
    assertTrue(lastSheet().optString("title").startsWith("Choose a saved passkey for "));
  }
}
