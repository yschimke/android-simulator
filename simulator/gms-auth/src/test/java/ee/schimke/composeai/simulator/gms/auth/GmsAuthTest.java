package ee.schimke.composeai.simulator.gms.auth;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Intent;
import com.google.android.gms.auth.api.signin.GoogleSignInAccount;
import com.google.android.gms.common.api.ApiException;
import com.google.android.gms.tasks.Task;
import ee.schimke.composeai.simulator.LaunchState;
import ee.schimke.composeai.simulator.PlayServices;
import java.lang.reflect.Method;
import java.util.ArrayDeque;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

public class GmsAuthTest {

  private final Queue<Runnable> queue = new ArrayDeque<>();
  private GmsAuth auth;
  private ClassLoader loader;

  @Before
  public void setUp() {
    PlayServices.set(PlayServices.State.INSTALLED);
    auth = GmsAuth.installForTest(null, queue::add);
    loader = getClass().getClassLoader();
  }

  @After
  public void tearDown() {
    LaunchState.reset();
    GmsAuth.resetCurrent();
    PlayServices.set(PlayServices.State.INSTALLED);
  }

  private void drain() {
    while (!queue.isEmpty()) queue.poll().run();
  }

  private static Object call(Object target, String method, Class<?>[] types, Object... args)
      throws Exception {
    Method m = target.getClass().getMethod(method, types);
    m.setAccessible(true);
    return m.invoke(target, args);
  }

  @Test
  public void identitySignInAndSignOutFlow() throws Exception {
    Object signIn = GmsAuthClients.signInClient(null, loader);

    Task<?> begin = (Task<?>) call(signIn, "beginSignIn", new Class<?>[] {Object.class}, new Object());
    assertFalse(begin.isComplete());
    drain();
    assertTrue(begin.isSuccessful());
    assertNotNull(begin.getResult());

    Object cred = call(signIn, "getSignInCredentialFromIntent", new Class<?>[] {Intent.class}, (Object) null);
    assertEquals("simulator@example.com", call(cred, "getId", new Class<?>[0]));

    Task<?> signOut = (Task<?>) call(signIn, "signOut", new Class<?>[0]);
    drain();
    assertTrue(signOut.isSuccessful());
    assertFalse(auth.isSignedIn());

    Task<?> beginSignedOut =
        (Task<?>) call(signIn, "beginSignIn", new Class<?>[] {Object.class}, new Object());
    drain();
    assertFalse(beginSignedOut.isSuccessful());
    assertEquals(
        GmsAuth.STATUS_SIGN_IN_REQUIRED,
        ((ApiException) beginSignedOut.getException()).getStatusCode());
  }

  @Test
  public void googleSignInAndAuthorizationReflectAuthCommand() throws Exception {
    auth.command(
        new JSONObject()
            .put("action", "signIn")
            .put("email", "alice@example.com")
            .put("displayName", "Alice")
            .put("accessToken", "ya29.alice")
            .put("appSignedIn", true));

    GoogleSignInAccount account =
        (GoogleSignInAccount) GmsAuthClients.lastSignedInAccount(null, loader);
    assertNotNull(account);
    assertEquals("alice@example.com", account.getEmail());
    assertEquals("Alice", account.getDisplayName());

    Object authz = GmsAuthClients.authorizationClient(null, loader);
    Task<?> t = (Task<?>) call(authz, "authorize", new Class<?>[] {Object.class}, new Object());
    drain();
    assertTrue(t.isSuccessful());
    assertEquals("ya29.alice", call(t.getResult(), "getAccessToken", new Class<?>[0]));

    auth.command(new JSONObject().put("action", "signOut"));
    assertNull(GmsAuthClients.lastSignedInAccount(null, loader));
  }

  @Test
  public void authorizeAsksForConsentOnceThenGrantsAtOnce() throws Exception {
    Object authz = GmsAuthClients.authorizationClient(null, loader);
    Object request =
        com.google.android.gms.auth.api.identity.TestAuthorizationRequest.of("email");

    // The first request for a scope: a resolution, no token, as Play services' account screen.
    Task<?> first = (Task<?>) call(authz, "authorize", new Class<?>[] {Object.class}, request);
    drain();
    assertTrue(first.isSuccessful());
    assertNull(call(first.getResult(), "getAccessToken", new Class<?>[0]));

    // Backing out of the screen: CANCELED, and still no grant.
    try {
      call(authz, "getAuthorizationResultFromIntent", new Class<?>[] {Intent.class}, (Object) null);
      throw new AssertionError("expected a cancel");
    } catch (java.lang.reflect.InvocationTargetException e) {
      assertEquals(GmsAuth.STATUS_CANCELED, ((ApiException) e.getCause()).getStatusCode());
    }
    Task<?> again = (Task<?>) call(authz, "authorize", new Class<?>[] {Object.class}, request);
    drain();
    assertNull(call(again.getResult(), "getAccessToken", new Class<?>[0]));

    // The person picks the account: the scope is granted, and the next request is answered at once.
    auth.finishGrant(0, auth.lastPendingGrant());
    Task<?> granted = (Task<?>) call(authz, "authorize", new Class<?>[] {Object.class}, request);
    drain();
    assertNotNull(call(granted.getResult(), "getAccessToken", new Class<?>[0]));

    // A new scope asks again; revokeAccess forgets every grant.
    Object drive =
        com.google.android.gms.auth.api.identity.TestAuthorizationRequest.of(
            "https://www.googleapis.com/auth/drive.appdata");
    Task<?> more = (Task<?>) call(authz, "authorize", new Class<?>[] {Object.class}, drive);
    drain();
    assertNull(call(more.getResult(), "getAccessToken", new Class<?>[0]));
    auth.revokeAccess();
    Task<?> revoked = (Task<?>) call(authz, "authorize", new Class<?>[] {Object.class}, request);
    drain();
    assertNull(call(revoked.getResult(), "getAccessToken", new Class<?>[0]));
  }

  @Test
  public void grantsAreEachAccountsAndEachResolutionsAndSurviveARestart() throws Exception {
    auth.command(
        new JSONObject().put("addAccount", new JSONObject().put("email", "bob@example.com")));
    int email = auth.awaitGrant(java.util.List.of("email"));
    int drive = auth.awaitGrant(java.util.List.of("drive"));
    // The first resolution, consented after the second started, grants its own scope only.
    auth.finishGrant(0, email);
    assertTrue(auth.hasGrant(java.util.List.of("email")));
    assertFalse(auth.hasGrant(java.util.List.of("drive")));
    auth.finishGrant(0, drive);
    assertTrue(auth.hasGrant(java.util.List.of("drive")));

    // Another account has none of them; switching back finds them again.
    String first = auth.describe().getString("email");
    auth.command(new JSONObject().put("selectAccount", "bob@example.com"));
    assertFalse(auth.hasGrant(java.util.List.of("email")));
    auth.command(new JSONObject().put("selectAccount", first));
    assertTrue(auth.hasGrant(java.util.List.of("email")));

    // Consented by one account, read after switching to another: the consenting account's.
    int later = auth.awaitGrant(java.util.List.of("calendar"));
    auth.consentedBy(later);
    String aliceId = auth.describe().getString("userId");
    auth.command(new JSONObject().put("selectAccount", "bob@example.com"));
    assertEquals(aliceId, auth.finishGrant(0, later));
    assertFalse(auth.hasGrant(java.util.List.of("calendar")));
    auth.command(new JSONObject().put("selectAccount", first));
    assertTrue(auth.hasGrant(java.util.List.of("calendar")));

    // A grant leaves with its account: an account added later, even on a reused id, has none.
    int bobs = auth.awaitGrant(java.util.List.of("contacts"));
    auth.command(new JSONObject().put("selectAccount", "bob@example.com"));
    auth.consentedBy(bobs);
    auth.finishGrant(0, bobs);
    assertTrue(auth.hasGrant(java.util.List.of("contacts")));
    // Bob consents to another resolution and leaves before the app reads it: it is voided.
    int voided = auth.awaitGrant(java.util.List.of("photos"));
    auth.consentedBy(voided);
    auth.command(new JSONObject().put("removeAccount", "bob@example.com"));
    assertTrue(auth.takeVoidedGrant(voided));
    auth.command(new JSONObject().put("addAccount", new JSONObject().put("email", "carol@example.com")));
    auth.command(new JSONObject().put("selectAccount", "carol@example.com"));
    assertFalse(auth.hasGrant(java.util.List.of("contacts")));
    auth.command(new JSONObject().put("selectAccount", first));

    // Consented, then revoked before the app read it: voided too.
    int revoked = auth.awaitGrant(java.util.List.of("tasks"));
    auth.consentedBy(revoked);
    auth.revokeAccess();
    assertTrue(auth.takeVoidedGrant(revoked));
    assertFalse(auth.hasGrant(java.util.List.of("tasks")));
    int regrant = auth.awaitGrant(java.util.List.of("email", "drive"));
    auth.consentedBy(regrant);
    auth.finishGrant(0, regrant);

    // A restart on the same device keeps them.
    JSONObject beforeSignOut = auth.saveAccount();
    int signedOut = auth.awaitGrant(java.util.List.of("fitness"));
    auth.consentedBy(signedOut);
    auth.command(new JSONObject().put("action", "signOut"));
    assertTrue("signing the device out voids it", auth.takeVoidedGrant(signedOut));
    auth.loadAccount(beforeSignOut);
    JSONObject saved = beforeSignOut;
    GmsAuth restarted = GmsAuth.installForTest(null, queue::add);
    restarted.loadAccount(saved);
    assertTrue(restarted.hasGrant(java.util.List.of("email", "drive")));
  }

  @Test
  public void phoneNumberHintFromIntentThrowsCanceledWithoutANumber() throws Exception {
    Object signIn = GmsAuthClients.signInClient(null, loader);
    try {
      call(signIn, "getPhoneNumberFromIntent", new Class<?>[] {Intent.class}, (Object) null);
      throw new AssertionError("expected a failure");
    } catch (java.lang.reflect.InvocationTargetException e) {
      assertEquals(GmsAuth.STATUS_INTERNAL_ERROR, ((ApiException) e.getCause()).getStatusCode());
    }
  }

  @Test
  public void phoneHintKnobTakesPickOrCancel() throws Exception {
    auth.command(new JSONObject().put("phoneHint", "cancel"));
    try {
      auth.command(new JSONObject().put("phoneHint", "maybe"));
      throw new AssertionError("expected a refusal");
    } catch (IllegalArgumentException expected) {
      assertTrue(expected.getMessage().contains("pick or cancel"));
    }
  }

  @Test
  public void silentSignInFailsWithPlayServicesWording() throws Exception {
    Task<?> t = (Task<?>) GmsAuthClients.googleSilentSignIn(null, loader);
    drain();
    ApiException e = (ApiException) t.getException();
    assertEquals(GmsAuth.STATUS_SIGN_IN_REQUIRED, e.getStatusCode());
    assertEquals("4: 4: ", e.getMessage());
  }

  /** What the picker delivered: the status per request, in order. */
  private final java.util.List<Integer> delivered = new java.util.ArrayList<>();

  private final java.util.List<JSONObject> prompts = new java.util.ArrayList<>();

  private final GmsAuth.PickerSink sink =
      new GmsAuth.PickerSink() {
        @Override
        public void deliver(android.app.Activity requester, int requestCode, int status) {
          delivered.add(status);
        }

        @Override
        public void event(JSONObject event) {
          prompts.add(event);
        }
      };

  @Test
  public void aFreshInstallIsNotSignedInUntilThePickerSignsItIn() throws Exception {
    // The device has its account; the app has not signed in with it yet.
    assertTrue(auth.isSignedIn());
    assertNull(GmsAuthClients.lastSignedInAccount(null, loader));
    assertFalse(auth.describe().getBoolean("appSignedIn"));

    auth.showPicker(null, 1, sink);
    assertEquals(java.util.List.of(0), delivered);
    assertEquals("answered", prompts.get(0).getString("state"));

    // Read at once by an ActivityResultContract's parseResult, as Play services' task is complete.
    Task<?> fromIntent = (Task<?>) GmsAuthClients.signedInAccountFromIntent(null, null, loader);
    assertTrue(fromIntent.isComplete());
    assertEquals(
        "simulator@example.com", ((GoogleSignInAccount) fromIntent.getResult()).getEmail());
    assertEquals(
        "simulator@example.com",
        ((GoogleSignInAccount) GmsAuthClients.lastSignedInAccount(null, loader)).getEmail());
    JSONObject described = auth.describe();
    assertTrue(described.getBoolean("appSignedIn"));
    assertTrue(described.getBoolean("authorized"));
  }

  @Test
  public void appSignOutKeepsTheDeviceAccountAndSilentSignInReturns() throws Exception {
    auth.command(new JSONObject().put("appSignedIn", true));
    assertNotNull(GmsAuthClients.lastSignedInAccount(null, loader));

    Task<?> signOut = (Task<?>) GmsAuthClients.googleSignOut(null, loader);
    assertFalse(signOut.isComplete());
    drain();
    assertTrue(signOut.isSuccessful());
    assertNull(GmsAuthClients.lastSignedInAccount(null, loader));
    assertTrue("the device keeps its account", auth.isSignedIn());

    // A returning user: silentSignIn signs the app back in without the picker.
    Task<?> silent = (Task<?>) GmsAuthClients.googleSilentSignIn(null, loader);
    drain();
    assertTrue(silent.isSuccessful());
    assertNotNull(GmsAuthClients.lastSignedInAccount(null, loader));

    Task<?> revoke = (Task<?>) GmsAuthClients.googleRevokeAccess(null, loader);
    drain();
    assertTrue(revoke.isSuccessful());
    assertNull(GmsAuthClients.lastSignedInAccount(null, loader));
    assertFalse(auth.describe().getBoolean("authorized"));
    Task<?> silentAfterRevoke = (Task<?>) GmsAuthClients.googleSilentSignIn(null, loader);
    drain();
    assertEquals(
        GmsAuth.STATUS_SIGN_IN_REQUIRED,
        ((ApiException) silentAfterRevoke.getException()).getStatusCode());
  }

  @Test
  public void askWaitsForTheAnswerAndCanAddAnAccount() throws Exception {
    auth.command(new JSONObject().put("action", "signOut").put("picker", "ask"));
    auth.showPicker(null, 7, sink);
    assertTrue(delivered.isEmpty());
    JSONObject prompt = prompts.get(0);
    assertEquals("googleSignIn", prompt.getString("kind"));
    assertEquals("waiting", prompt.getString("state"));
    assertEquals(0, prompt.getJSONArray("accounts").length());
    assertEquals(1, auth.describe().getJSONArray("waiting").length());

    // Adding an account in the picker: the device signs in as it, and the app with it, once the
    // first sign-in's consent is given.
    JSONObject picked =
        auth.command(
            new JSONObject()
                .put("answer", "account")
                .put("email", "alice@example.com")
                .put("displayName", "Alice"));
    assertEquals("consent", picked.getJSONObject("answered").getString("step"));
    assertTrue(delivered.isEmpty());
    JSONObject reply = auth.command(new JSONObject().put("answer", "continue"));
    assertEquals(java.util.List.of(0), delivered);
    assertTrue(reply.getBoolean("signedIn"));
    assertTrue(reply.getBoolean("appSignedIn"));
    assertEquals("alice@example.com", reply.getString("email"));
    assertFalse(reply.has("waiting"));
  }

  @Test
  public void thePickerCancelsAndFails() throws Exception {
    auth.command(new JSONObject().put("picker", "ask"));
    auth.showPicker(null, 1, sink);
    auth.showPicker(null, 2, sink);
    int second = auth.describe().getJSONArray("waiting").getJSONObject(1).getInt("requestId");
    auth.command(new JSONObject().put("answer", 7).put("requestId", second));
    auth.command(new JSONObject().put("answer", "cancel"));
    assertEquals(java.util.List.of(7, GmsAuth.STATUS_SIGN_IN_CANCELLED), delivered);
    assertFalse(auth.isAppSignedIn());

    auth.command(new JSONObject().put("picker", "auto").put("action", "signOut"));
    auth.showPicker(null, 3, sink);
    assertEquals(GmsAuth.STATUS_SIGN_IN_CANCELLED, (int) delivered.get(2));

    auth.command(new JSONObject().put("action", "signIn").put("errorCode", 7));
    auth.showPicker(null, 4, sink);
    assertEquals(7, (int) delivered.get(3));
  }

  private static java.util.List<String> emails(JSONObject described) throws Exception {
    java.util.List<String> out = new java.util.ArrayList<>();
    org.json.JSONArray accounts = described.optJSONArray("accounts");
    for (int i = 0; accounts != null && i < accounts.length(); i++) {
      out.add(accounts.getJSONObject(i).getString("email"));
    }
    return out;
  }

  @Test
  public void accountsAreAddedSelectedAndRemoved() throws Exception {
    JSONObject added =
        auth.command(new JSONObject().put("action", "addAccount").put("email", "ada.lovelace@example.com"));
    assertEquals(
        java.util.List.of("simulator@example.com", "ada.lovelace@example.com"), emails(added));
    JSONObject ada = added.getJSONArray("accounts").getJSONObject(1);
    assertEquals("Ada Lovelace", ada.getString("displayName"));
    assertEquals("sim-google-user-2", ada.getString("userId"));

    // The control panel's form: an email in a field, and its empty boxes are ignored.
    auth.command(new JSONObject().put("addAccount", "bob@example.com").put("removeAccount", ""));
    JSONObject selected =
        auth.command(new JSONObject().put("action", "selectAccount").put("email", "bob@example.com"));
    assertEquals("bob@example.com", selected.getString("email"));
    assertEquals(
        java.util.List.of("bob@example.com", "simulator@example.com", "ada.lovelace@example.com"),
        emails(selected));

    JSONObject removed = auth.command(new JSONObject().put("removeAccount", "bob@example.com"));
    assertEquals("simulator@example.com", removed.getString("email"));
    auth.command(new JSONObject().put("removeAccount", "simulator@example.com"));
    JSONObject last =
        auth.command(new JSONObject().put("action", "removeAccount").put("email", "ada.lovelace@example.com"));
    assertFalse(last.getBoolean("signedIn"));

    // Adding to a signed-out device makes it the current account.
    JSONObject first = auth.command(new JSONObject().put("addAccount", "carol@example.com"));
    assertTrue(first.getBoolean("signedIn"));
    assertEquals("carol@example.com", first.getString("email"));
  }

  @Test(expected = IllegalArgumentException.class)
  public void removingAnAccountTheDeviceDoesNotHaveIsAnError() throws Exception {
    auth.command(new JSONObject().put("removeAccount", "nobody@example.com"));
  }

  @Test
  public void theAppKeepsItsAccountWhileAnotherIsCurrentUntilItIsRemoved() throws Exception {
    auth.command(new JSONObject().put("addAccount", "bob@example.com"));
    JSONObject signedIn = auth.command(new JSONObject().put("appSignedIn", "bob@example.com"));
    assertEquals("bob@example.com", signedIn.getString("appAccount"));

    auth.command(new JSONObject().put("selectAccount", "simulator@example.com"));
    GoogleSignInAccount last = (GoogleSignInAccount) GmsAuthClients.lastSignedInAccount(null, loader);
    assertEquals("bob@example.com", last.getEmail());

    auth.command(new JSONObject().put("removeAccount", "bob@example.com"));
    assertNull(GmsAuthClients.lastSignedInAccount(null, loader));
    assertFalse(auth.describe().getBoolean("appSignedIn"));
  }

  @Test
  public void thePickerOffersEveryAccountAndAnAnswerPicksOne() throws Exception {
    auth.command(
        new JSONObject()
            .put("picker", "ask")
            .put(
                "accounts",
                new org.json.JSONArray()
                    .put("ada@example.com")
                    .put(new JSONObject().put("email", "bob@example.com").put("displayName", "Bob B"))));
    auth.showPicker(null, 1, sink);
    org.json.JSONArray offered = prompts.get(0).getJSONArray("accounts");
    assertEquals(2, offered.length());
    assertEquals("Bob B", offered.getJSONObject(1).getString("displayName"));

    JSONObject reply =
        auth.command(
            new JSONObject()
                .put("answer", "account")
                .put("email", "bob@example.com")
                .put("consent", true));
    assertEquals(java.util.List.of(0), delivered);
    assertEquals("bob@example.com", reply.getString("appAccount"));
    assertEquals("Bob B", reply.getString("displayName"));
    assertEquals(java.util.List.of("bob@example.com", "ada@example.com"), emails(reply));
  }

  @Test
  public void aFirstSignInAsksForConsentAndAReturningOneDoesNot() throws Exception {
    auth.command(new JSONObject().put("picker", "ask").put("addAccount", "bob@example.com"));
    auth.showPicker(null, 1, sink);
    assertEquals("chooseAccount", prompts.get(0).getString("step"));
    assertFalse(
        prompts.get(0).getJSONArray("accounts").getJSONObject(0).getBoolean("authorized"));

    // Bob has not signed in to this app before: Google asks what it may share.
    auth.command(new JSONObject().put("answer", "account").put("email", "bob@example.com"));
    JSONObject consent = prompts.get(1);
    assertEquals("waiting", consent.getString("state"));
    assertEquals("consent", consent.getString("step"));
    assertEquals("bob@example.com", consent.getJSONObject("account").getString("email"));
    assertEquals("name", consent.getJSONArray("shares").getString(0));
    assertEquals(
        "consent",
        auth.describe().getJSONArray("waiting").getJSONObject(0).getString("step"));

    // Cancelling the consent backs out, and grants nothing.
    auth.command(new JSONObject().put("answer", "cancel"));
    assertEquals(java.util.List.of(GmsAuth.STATUS_SIGN_IN_CANCELLED), delivered);
    assertFalse(auth.isAppSignedIn());
    assertFalse(auth.describe().getBoolean("authorized"));

    // Continue grants it.
    auth.showPicker(null, 2, sink);
    auth.command(new JSONObject().put("answer", "account").put("email", "bob@example.com"));
    auth.command(new JSONObject().put("answer", "continue"));
    assertEquals(0, (int) delivered.get(1));
    assertTrue(auth.describe().getBoolean("authorized"));

    // Signed out of the app, Bob is a returning user: picking him signs straight in.
    auth.appSignOut();
    auth.showPicker(null, 3, sink);
    auth.command(new JSONObject().put("answer", "account").put("email", "bob@example.com"));
    assertEquals(0, (int) delivered.get(2));
    assertTrue(auth.isAppSignedIn());

    // Another account is still new to the app; revoking Bob's grant makes him new again.
    auth.appSignOut();
    auth.showPicker(null, 4, sink);
    JSONObject other =
        auth.command(
            new JSONObject().put("answer", "account").put("email", "simulator@example.com"));
    assertEquals("consent", other.getJSONObject("answered").getString("step"));
    auth.command(new JSONObject().put("answer", "cancel"));
    auth.command(new JSONObject().put("selectAccount", "bob@example.com"));
    auth.revokeAccess();
    auth.showPicker(null, 5, sink);
    JSONObject revoked =
        auth.command(new JSONObject().put("answer", "account").put("email", "bob@example.com"));
    assertEquals("consent", revoked.getJSONObject("answered").getString("step"));
  }

  @Test
  public void consentSignsInTheAccountItWasShownFor() throws Exception {
    auth.command(new JSONObject().put("picker", "ask").put("addAccount", "bob@example.com"));
    auth.showPicker(null, 1, sink);
    auth.command(new JSONObject().put("answer", "account").put("email", "bob@example.com"));
    auth.command(new JSONObject().put("selectAccount", "simulator@example.com"));
    JSONObject reply = auth.command(new JSONObject().put("answer", "continue"));
    assertEquals("bob@example.com", reply.getString("appAccount"));
    assertEquals("bob@example.com", reply.getString("email"));

    // Removed while its consent waited: the sign-in is cancelled.
    auth.appSignOut();
    auth.command(new JSONObject().put("addAccount", "carol@example.com"));
    auth.showPicker(null, 2, sink);
    auth.command(new JSONObject().put("answer", "account").put("email", "carol@example.com"));
    auth.command(new JSONObject().put("removeAccount", "carol@example.com"));
    try {
      auth.command(new JSONObject().put("answer", "continue"));
      org.junit.Assert.fail("expected the removed account to fail the consent");
    } catch (IllegalArgumentException expected) {
      // reported to the agent
    }
    assertEquals(GmsAuth.STATUS_SIGN_IN_CANCELLED, (int) delivered.get(1));
    assertFalse(auth.isAppSignedIn());
  }

  @Test
  public void theOnScreenPickerShowsConsentThenSignsIn() throws Exception {
    java.util.List<Object> screen = new java.util.ArrayList<>();
    GmsAuth.PickerSink onScreen =
        new GmsAuth.PickerSink() {
          @Override
          public void deliver(android.app.Activity requester, int requestCode, int status) {
            delivered.add(status);
          }

          @Override
          public void event(JSONObject event) {
            prompts.add(event);
          }

          @Override
          public GmsAuth.PickerScreen showScreen(int requestId) {
            return new GmsAuth.PickerScreen() {
              @Override
              public void complete(int status) {
                screen.add(status);
              }

              @Override
              public void showConsent(JSONObject account) {
                screen.add(account.optString("email"));
              }
            };
          }
        };
    auth.command(new JSONObject().put("picker", "ask"));
    auth.showPicker(null, 1, onScreen);
    int id = prompts.get(0).getInt("requestId");
    auth.pickOnScreen(id, "simulator@example.com");
    assertEquals(java.util.List.of("simulator@example.com"), screen);
    auth.consentOnScreen(id, true);
    assertEquals(java.util.List.of("simulator@example.com", 0), screen);
    assertTrue(auth.isAppSignedIn());

    // The second time, the tap signs in at once.
    auth.appSignOut();
    auth.showPicker(null, 2, onScreen);
    auth.pickOnScreen(prompts.get(prompts.size() - 1).getInt("requestId"), "simulator@example.com");
    assertEquals(java.util.List.of("simulator@example.com", 0, 0), screen);
  }

  @Test
  public void replacingTheAccountsEndsTheAppsSignInWhenItsAccountLeaves() throws Exception {
    auth.command(new JSONObject().put("appSignedIn", true));
    String before = auth.describe().getString("userId");
    JSONObject replaced =
        auth.command(
            new JSONObject().put("accounts", new org.json.JSONArray().put("bob@example.com")));
    assertFalse(before.equals(replaced.getString("userId")));
    assertFalse(replaced.getBoolean("appSignedIn"));
    assertNull(GmsAuthClients.lastSignedInAccount(null, loader));

    // An account that stays keeps its id, its grant and the app's sign-in.
    auth.command(new JSONObject().put("appSignedIn", "bob@example.com"));
    String bob = auth.describe().getString("userId");
    JSONObject kept =
        auth.command(
            new JSONObject()
                .put("accounts", new org.json.JSONArray().put("ada@example.com").put("bob@example.com")));
    assertEquals("bob@example.com", kept.getString("appAccount"));
    org.json.JSONObject keptBob = kept.getJSONArray("accounts").getJSONObject(1);
    assertEquals(bob, keptBob.getString("userId"));
    assertTrue(keptBob.getBoolean("authorized"));
  }

  @Test
  public void tappingAnAccountRemovedMeanwhileCancels() throws Exception {
    auth.command(new JSONObject().put("picker", "ask").put("addAccount", "bob@example.com"));
    auth.showPicker(null, 1, sink);
    int id = prompts.get(0).getInt("requestId");
    auth.command(new JSONObject().put("removeAccount", "bob@example.com"));
    auth.pickOnScreen(id, "bob@example.com");
    assertEquals(java.util.List.of(GmsAuth.STATUS_SIGN_IN_CANCELLED), delivered);
    assertFalse(auth.describe().has("waiting"));
  }

  @Test
  public void thePickersResultIsTheAccountPickedEvenAfterAnotherIsSelected() throws Exception {
    auth.command(
        new JSONObject()
            .put("picker", "ask")
            .put("addAccount", new JSONObject().put("email", "bob@example.com").put("authorized", true)));
    auth.showPicker(null, 1, sink);
    auth.command(new JSONObject().put("answer", "account").put("email", "bob@example.com"));
    auth.command(new JSONObject().put("selectAccount", "simulator@example.com"));
    // The app reads its result now, as a retained intent would be read later.
    Task<?> result = (Task<?>) GmsAuthClients.signedInAccountFromIntent(null, null, loader);
    assertEquals("bob@example.com", ((GoogleSignInAccount) result.getResult()).getEmail());
    assertEquals("bob@example.com", auth.describe().getString("appAccount"));
  }

  @Test
  public void aNewAccountNeverInheritsADepartedAccountsSignIn() throws Exception {
    auth.command(new JSONObject().put("appSignedIn", true));
    auth.command(new JSONObject().put("action", "signOut"));
    JSONObject bob = auth.command(new JSONObject().put("addAccount", "bob@example.com"));
    assertFalse(bob.getBoolean("appSignedIn"));

    // Signed out by the field, which keeps the app's saved account for when it returns.
    auth.command(new JSONObject().put("appSignedIn", true));
    String before = auth.describe().getString("userId");
    auth.command(new JSONObject().put("signedIn", false));
    JSONObject carol = auth.command(new JSONObject().put("addAccount", "carol@example.com"));
    assertFalse(before.equals(carol.getString("userId")));
    assertFalse(carol.getBoolean("appSignedIn"));
  }

  @Test
  public void silentSignInAndRevokeFollowTheAppsAccountNotTheCurrentOne() throws Exception {
    auth.command(new JSONObject().put("addAccount", "bob@example.com"));
    auth.command(new JSONObject().put("appSignedIn", "bob@example.com"));
    auth.command(new JSONObject().put("selectAccount", "simulator@example.com"));

    assertTrue(auth.silentSignIn());
    assertEquals("bob@example.com", auth.describe().getString("appAccount"));
    assertFalse("the current account was not granted", auth.describe().getBoolean("authorized"));

    auth.revokeAccess();
    assertFalse(auth.isAppSignedIn());
    auth.command(new JSONObject().put("selectAccount", "bob@example.com"));
    assertFalse("Bob's grant is gone", auth.describe().getBoolean("authorized"));
    assertFalse(auth.silentSignIn());
  }

  @Test
  public void otherAccountsMoveWithTheAppsData() throws Exception {
    auth.command(new JSONObject().put("addAccount", "bob@example.com"));
    JSONObject saved = auth.store().save(ee.schimke.composeai.simulator.PlayServicesData.Move.CLOUD);
    GmsAuth restored = GmsAuth.installForTest(null, queue::add);
    restored.store().load(saved);
    assertEquals(
        java.util.List.of("simulator@example.com", "bob@example.com"),
        emails(restored.describe()));
  }

  @Test(expected = IllegalArgumentException.class)
  public void anAnswerWithNothingWaitingIsAnError() throws Exception {
    auth.command(new JSONObject().put("answer", "cancel"));
  }

  @Test
  public void signedInAccountFromIntentFailsAtOnceWithTheErrorCode() throws Exception {
    auth.command(new JSONObject().put("errorCode", 7));
    Task<?> t = (Task<?>) GmsAuthClients.signedInAccountFromIntent(null, null, loader);
    assertTrue(t.isComplete());
    assertEquals(7, ((ApiException) t.getException()).getStatusCode());
    assertFalse(auth.isAppSignedIn());

    auth.command(new JSONObject().put("errorCode", 0).put("action", "signOut"));
    Task<?> signedOut = (Task<?>) GmsAuthClients.signedInAccountFromIntent(null, null, loader);
    assertEquals(
        GmsAuth.STATUS_SIGN_IN_REQUIRED, ((ApiException) signedOut.getException()).getStatusCode());
  }

  @Test
  public void theAccountMovesWithTheAppsData() throws Exception {
    auth.command(
        new JSONObject()
            .put("action", "signIn")
            .put("email", "alice@example.com")
            .put("displayName", "Alice")
            .put("authorized", true)
            .put("errorCode", 7));
    JSONObject saved = auth.store().save(ee.schimke.composeai.simulator.PlayServicesData.Move.CLOUD);
    assertFalse(saved.has("errorCode"));

    GmsAuth restored = GmsAuth.installForTest(null, queue::add);
    assertEquals("simulator@example.com", restored.describe().getString("email"));
    restored.store().load(saved);
    JSONObject after = restored.describe(true);
    assertTrue(after.getBoolean("signedIn"));
    assertEquals("alice@example.com", after.getString("email"));
    assertEquals("Alice", after.getString("displayName"));
    assertTrue(after.getBoolean("authorized"));
    assertEquals(0, after.getInt("errorCode"));
    assertTrue(after.getString("idToken"), decodedClaims(after).contains("alice@example.com"));

    restored.command(new JSONObject().put("action", "signOut"));
    JSONObject signedOut =
        restored.store().save(ee.schimke.composeai.simulator.PlayServicesData.Move.REINSTALL);
    GmsAuth again = GmsAuth.installForTest(null, queue::add);
    again.store().load(signedOut);
    assertFalse(again.isSignedIn());
    assertFalse(again.describe(true).getBoolean("authorized"));
  }

  private static String decodedClaims(JSONObject described) throws Exception {
    return new String(
        java.util.Base64.getUrlDecoder().decode(described.getString("idToken").split("\\.")[1]),
        java.nio.charset.StandardCharsets.UTF_8);
  }

  @Test
  public void smsRetrieverAndFidoChecksWork() throws Exception {
    Task<?> smsTask = (Task<?>) GmsAuthClients.startSmsRetriever(null, loader);
    drain();
    assertTrue(smsTask.isSuccessful());
    assertTrue(auth.describe().getBoolean("smsRetrieverActive"));

    Task<?> fidoOn = (Task<?>) GmsAuthClients.fidoPlatformAuthenticatorAvailable(null, loader);
    drain();
    assertEquals(Boolean.TRUE, fidoOn.getResult());

    auth.command(new JSONObject().put("fidoAvailable", false));
    Task<?> fidoOff = (Task<?>) GmsAuthClients.fidoPlatformAuthenticatorAvailable(null, loader);
    drain();
    assertEquals(Boolean.FALSE, fidoOff.getResult());
  }

  @Test
  public void configuredErrorCodeFailsTasks() throws Exception {
    auth.command(new JSONObject().put("errorCode", GmsAuth.STATUS_CANCELED));
    Object signIn = GmsAuthClients.signInClient(null, loader);
    Task<?> t = (Task<?>) call(signIn, "beginSignIn", new Class<?>[] {Object.class}, new Object());
    drain();
    assertFalse(t.isSuccessful());
    assertEquals(GmsAuth.STATUS_CANCELED, ((ApiException) t.getException()).getStatusCode());
  }

  @Test
  public void credentialSavingClientReturnsTypedResultsAndSyncStatus() throws Exception {
    Object saving = GmsAuthClients.credentialSavingClient(null, loader);

    Task<?> savePw =
        (Task<?>) call(saving, "savePassword", new Class<?>[] {Object.class}, new Object());
    drain();
    assertTrue(savePw.isSuccessful());
    assertNotNull(savePw.getResult());
    assertEquals(
        "com.google.android.gms.auth.api.identity.SavePasswordResult",
        savePw.getResult().getClass().getName());

    Task<?> saveLink =
        (Task<?>)
            call(saving, "saveAccountLinkingToken", new Class<?>[] {Object.class}, new Object());
    drain();
    assertTrue(saveLink.isSuccessful());
    assertNotNull(saveLink.getResult());
    assertEquals(
        "com.google.android.gms.auth.api.identity.SaveAccountLinkingTokenResult",
        saveLink.getResult().getClass().getName());

    Object status = call(saving, "getStatusFromIntent", new Class<?>[] {Intent.class}, (Object) null);
    assertEquals(
        "com.google.android.gms.common.api.Status", status.getClass().getName());
  }

  @Test
  public void defaultsAreOverridableWithoutAnAction() throws Exception {
    JSONObject full =
        auth.command(
            new JSONObject()
                .put("signedIn", false)
                .put("email", "bob@example.com")
                .put("scopes", new org.json.JSONArray().put("openid").put("drive"))
                .put("full", true));
    assertFalse(full.getBoolean("signedIn"));
    assertEquals("bob@example.com", full.getString("email"));
    assertEquals("drive", full.getJSONArray("scopes").getString(1));
  }

  @Test
  public void idTokenFollowsTheAccountUnlessSet() throws Exception {
    String defaults = auth.describe(true).getString("idToken");
    auth.command(new JSONObject().put("email", "carol@example.com"));
    String changed = auth.describe(true).getString("idToken");
    String payload =
        new String(
            java.util.Base64.getUrlDecoder().decode(changed.split("\\.")[1]),
            java.nio.charset.StandardCharsets.UTF_8);
    assertTrue(payload, payload.contains("carol@example.com"));
    assertFalse(defaults.equals(changed));

    auth.command(new JSONObject().put("idToken", "fixed.token.value").put("email", "d@example.com"));
    assertEquals("fixed.token.value", auth.describe(true).getString("idToken"));
  }

  @Test
  public void launchStateIsTheBaselineAndClearReturnsToIt() throws Exception {
    LaunchState.load(
        new JSONObject(
            "{\"auth\":[{\"email\":\"preset@example.com\",\"signedIn\":false},"
                + "{\"displayName\":\"Preset\"}],\"battery\":{\"level\":10}}"));
    GmsAuth preset = GmsAuth.installForTest(null, queue::add);
    JSONObject before = preset.describe(true);
    assertFalse(before.getBoolean("signedIn"));
    assertEquals("preset@example.com", before.getString("email"));
    assertEquals("Preset", before.getString("displayName"));
    // Taken by the engine, so Session does not apply it again; battery is left for Session.
    assertFalse(LaunchState.remaining().containsKey("auth"));
    assertTrue(LaunchState.remaining().containsKey("battery"));

    preset.command(new JSONObject().put("action", "signIn").put("email", "other@example.com"));
    assertEquals("other@example.com", preset.describe().getString("email"));
    JSONObject cleared = preset.command(new JSONObject().put("action", "clear").put("full", true));
    assertEquals("preset@example.com", cleared.getString("email"));
    assertFalse(cleared.getBoolean("signedIn"));
  }

  @Test(expected = IllegalArgumentException.class)
  public void unknownActionIsAnError() throws Exception {
    auth.command(new JSONObject().put("action", "signin"));
  }

  @Test
  public void launchStateActionsMeanWhatTheCommandsMean() throws Exception {
    LaunchState.load(new JSONObject("{\"auth\":{\"action\":\"signOut\"}}"));
    GmsAuth preset = GmsAuth.installForTest(null, queue::add);
    assertFalse(preset.isSignedIn());
  }

  @Test(expected = IllegalArgumentException.class)
  public void smsIsNotALaunchState() throws Exception {
    LaunchState.load(new JSONObject("{\"auth\":{\"action\":\"sms\",\"message\":\"1\"}}"));
    GmsAuth.installForTest(null, queue::add);
  }

  @Test
  public void theRequestIdIsNotTheAccountId() throws Exception {
    JSONObject reply = auth.command(new JSONObject().put("id", 7).put("email", "e@example.com"));
    assertEquals(GmsAuth.DEFAULT_USER_ID, reply.getString("userId"));
    reply = auth.command(new JSONObject().put("id", 8).put("userId", "u-42"));
    assertEquals("u-42", reply.getString("userId"));
  }

  /** SMS Retriever and User Consent, as Play services 26.48.32 answers them on an emulator. */
  @Test
  public void userConsentListensOnceForACodeFromItsSender() {
    auth.startSmsUserConsent("5551234");
    assertNull("Another sender", auth.onIncomingSms("5559999", "Your code is 654321"));
    assertNull("No code in it", auth.onIncomingSms("5551234", "Hello there"));
    assertEquals("smsUserConsent", auth.onIncomingSms("5551234", "Your verification code is 654321"));
    assertNull("Once", auth.onIncomingSms("5551234", "Your verification code is 111222"));

    auth.startSmsUserConsent(null);
    assertEquals("Any sender, a code of letters and digits", "smsUserConsent",
        auth.onIncomingSms("5559999", "Use AB12CD to sign in"));
  }

  @Test
  public void theRetrieverNeedsTheAppsHash() {
    auth.markSmsRetrieverActive(true);
    assertNull("No app hash without the app", auth.onIncomingSms("5551234", "<#> Your code is 123456"));
  }

  @Test
  public void clearEndsTheListenAndInjectionConsumesIt() throws Exception {
    auth.command(new JSONObject().put("smsConsent", "deny"));
    auth.startSmsUserConsent(null);
    auth.reset();
    assertNull("cleared", auth.onIncomingSms("5551234", "Your code is 654321"));
    assertEquals("allow", auth.describe().optString("smsConsent", "allow"));

    auth.startSmsUserConsent(null);
    auth.injectSms("Your code is 654321", loader);
    assertNull("the injected message completed it", auth.onIncomingSms("5551234", "Code 111222"));
  }
}
