package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Intent;
import ee.schimke.composeai.simulator.gms.auth.GmsAuthClients;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Play services legacy {@code GoogleSignInClient} shadow: the client {@code
 * GoogleSignIn.getClient} returns is a class bound to Play services, not an interface the
 * simulator can proxy, so its sign-in intent, sign-out, revoke and silent sign-in are answered here
 * from the {@code auth} engine instead of waiting on a Play services that never answers.
 */
@Implements(className = ShadowGoogleSignInClient.GOOGLE_SIGN_IN_CLIENT, isInAndroidSdk = false)
public class ShadowGoogleSignInClient {

  public static final String GOOGLE_SIGN_IN_CLIENT =
      "com.google.android.gms.auth.api.signin.GoogleSignInClient";

  @RealObject private Object realClient;

  @Implementation
  protected Intent getSignInIntent() {
    return GmsAuthClients.googleSignInIntent(null);
  }

  @Implementation
  protected Object signOut() {
    return GmsAuthClients.googleSignOut(null, loader());
  }

  @Implementation
  protected Object revokeAccess() {
    return GmsAuthClients.googleRevokeAccess(null, loader());
  }

  @Implementation
  protected Object silentSignIn() {
    return GmsAuthClients.googleSilentSignIn(null, loader());
  }

  private ClassLoader loader() {
    if (realClient != null) return realClient.getClass().getClassLoader();
    return Thread.currentThread().getContextClassLoader();
  }
}
