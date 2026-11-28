package ee.schimke.composeai.simulator.shadows.gms;

import ee.schimke.composeai.simulator.gms.cast.GmsCast;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.cast.framework.CastSession} routing Cast device,
 * volume/mute controls, and {@code RemoteMediaClient} to {@link GmsCast}.
 */
@Implements(className = ShadowCastSession.CAST_SESSION, isInAndroidSdk = false)
public class ShadowCastSession extends ShadowSession {

  public static final String CAST_SESSION = "com.google.android.gms.cast.framework.CastSession";
  private static final String CAST_DEVICE = "com.google.android.gms.cast.CastDevice";
  private static final String REMOTE_MEDIA_CLIENT =
      "com.google.android.gms.cast.framework.media.RemoteMediaClient";

  @RealObject private Object realSession;

  @Implementation
  protected @ClassName(CAST_DEVICE) Object getCastDevice() {
    ClassLoader loader =
        realSession != null
            ? realSession.getClass().getClassLoader()
            : ShadowCastSession.class.getClassLoader();
    return GmsCast.getOrCreate().getActiveCastDevice(loader);
  }

  @Implementation
  protected double getVolume() {
    return GmsCast.getOrCreate().getVolume();
  }

  @Implementation
  protected void setVolume(double volume) {
    GmsCast.getOrCreate().setVolume(volume);
  }

  @Implementation
  protected boolean isMute() {
    return GmsCast.getOrCreate().isMute();
  }

  @Implementation
  protected void setMute(boolean mute) {
    GmsCast.getOrCreate().setMute(mute);
  }

  @Implementation
  protected @ClassName(REMOTE_MEDIA_CLIENT) Object getRemoteMediaClient() {
    ClassLoader loader =
        realSession != null
            ? realSession.getClass().getClassLoader()
            : ShadowCastSession.class.getClassLoader();
    return GmsCast.getOrCreate().getRemoteMediaClient(loader);
  }
}
