package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.cast.GmsCast;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;

/**
 * Shadow for {@code com.google.android.gms.cast.framework.Session} providing connection state and
 * session ID from {@link GmsCast}.
 */
@Implements(className = ShadowSession.SESSION, isInAndroidSdk = false)
public class ShadowSession {

  public static final String SESSION = "com.google.android.gms.cast.framework.Session";

  @Implementation
  protected boolean isConnected() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().isConnected();
  }

  @Implementation
  protected boolean isConnecting() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().isConnecting();
  }

  @Implementation
  protected boolean isDisconnected() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().isDisconnected();
  }

  @Implementation
  protected boolean isDisconnecting() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().isDisconnecting();
  }

  @Implementation
  protected boolean isSuspended() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().isSuspended();
  }

  @Implementation
  protected String getSessionId() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getSessionId();
  }
}
