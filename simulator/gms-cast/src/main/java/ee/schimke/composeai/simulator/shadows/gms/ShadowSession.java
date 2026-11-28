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
    return GmsCast.getOrCreate().isConnected();
  }

  @Implementation
  protected boolean isConnecting() {
    return GmsCast.getOrCreate().isConnecting();
  }

  @Implementation
  protected boolean isDisconnected() {
    return GmsCast.getOrCreate().isDisconnected();
  }

  @Implementation
  protected boolean isDisconnecting() {
    return GmsCast.getOrCreate().isDisconnecting();
  }

  @Implementation
  protected boolean isSuspended() {
    return GmsCast.getOrCreate().isSuspended();
  }

  @Implementation
  protected String getSessionId() {
    return GmsCast.getOrCreate().getSessionId();
  }
}
