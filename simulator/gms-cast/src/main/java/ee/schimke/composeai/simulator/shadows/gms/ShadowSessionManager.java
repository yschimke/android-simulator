package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Intent;
import ee.schimke.composeai.simulator.gms.cast.GmsCast;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.cast.framework.SessionManager} routing session lookup,
 * lifecycle listeners, and {@code endCurrentSession} to {@link GmsCast}.
 */
@Implements(className = ShadowSessionManager.SESSION_MANAGER, isInAndroidSdk = false)
public class ShadowSessionManager {

  public static final String SESSION_MANAGER =
      "com.google.android.gms.cast.framework.SessionManager";
  private static final String SESSION = "com.google.android.gms.cast.framework.Session";
  private static final String CAST_SESSION = "com.google.android.gms.cast.framework.CastSession";
  private static final String SESSION_MANAGER_LISTENER =
      "com.google.android.gms.cast.framework.SessionManagerListener";

  @RealObject private Object realManager;

  @Implementation
  protected @ClassName(SESSION) Object getCurrentSession() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getCurrentSession();
  }

  @Implementation
  protected @ClassName(CAST_SESSION) Object getCurrentCastSession() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getCurrentCastSession();
  }

  @Implementation
  protected void endCurrentSession(boolean stopCasting) {
    GmsCast.checkMainThread();
    ClassLoader loader =
        realManager != null
            ? realManager.getClass().getClassLoader()
            : ShadowSessionManager.class.getClassLoader();
    GmsCast.getOrCreate().disconnect(stopCasting, loader);
  }

  @Implementation
  protected void startSession(Intent intent) {
    GmsCast.checkMainThread();
    ClassLoader loader =
        realManager != null
            ? realManager.getClass().getClassLoader()
            : ShadowSessionManager.class.getClassLoader();
    if (!GmsCast.getOrCreate().devicesSnapshot().isEmpty()) {
      GmsCast.getOrCreate().connect("", loader);
    }
  }

  @Implementation
  protected void addSessionManagerListener(@ClassName(SESSION_MANAGER_LISTENER) Object listener) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().addSessionManagerListener(listener, null);
  }

  @Implementation
  protected void addSessionManagerListener(
      @ClassName(SESSION_MANAGER_LISTENER) Object listener, Class<?> sessionClass) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().addSessionManagerListener(listener, sessionClass);
  }

  @Implementation
  protected void removeSessionManagerListener(
      @ClassName(SESSION_MANAGER_LISTENER) Object listener) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().removeSessionManagerListener(listener, null);
  }

  @Implementation
  protected void removeSessionManagerListener(
      @ClassName(SESSION_MANAGER_LISTENER) Object listener, Class<?> sessionClass) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().removeSessionManagerListener(listener, sessionClass);
  }
}
