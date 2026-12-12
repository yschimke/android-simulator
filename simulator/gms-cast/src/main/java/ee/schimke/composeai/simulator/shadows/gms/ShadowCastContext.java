package ee.schimke.composeai.simulator.shadows.gms;

import android.content.Context;
import ee.schimke.composeai.simulator.gms.cast.GmsCast;
import java.util.concurrent.Executor;
import org.robolectric.annotation.ClassName;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;

/**
 * Shadow for {@code com.google.android.gms.cast.framework.CastContext} routing shared instance
 * lookup, cast state, state listeners, and {@code SessionManager} to {@link GmsCast}.
 */
@Implements(className = ShadowCastContext.CAST_CONTEXT, isInAndroidSdk = false)
public class ShadowCastContext {

  public static final String CAST_CONTEXT = "com.google.android.gms.cast.framework.CastContext";
  private static final String SESSION_MANAGER =
      "com.google.android.gms.cast.framework.SessionManager";
  private static final String CAST_STATE_LISTENER =
      "com.google.android.gms.cast.framework.CastStateListener";
  private static final String TASK = "com.google.android.gms.tasks.Task";
  private static final String MEDIA_ROUTE_SELECTOR = "androidx.mediarouter.media.MediaRouteSelector";

  @RealObject private Object realContext;

  @Implementation
  protected static @ClassName(CAST_CONTEXT) Object getSharedInstance() {
    return GmsCast.getOrCreate().getSharedInstance(ShadowCastContext.class.getClassLoader());
  }

  @Implementation
  protected static @ClassName(CAST_CONTEXT) Object getSharedInstance(Context context) {
    GmsCast.checkMainThread();
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowCastContext.class.getClassLoader();
    return GmsCast.getOrCreate().getSharedInstance(loader);
  }

  @Implementation
  protected static @ClassName(TASK) Object getSharedInstance(Context context, Executor executor) {
    ClassLoader loader =
        context != null ? context.getClassLoader() : ShadowCastContext.class.getClassLoader();
    return GmsCast.getOrCreate().getSharedInstanceAsync(loader);
  }

  @Implementation
  protected int getCastState() {
    GmsCast.checkMainThread();
    return GmsCast.getOrCreate().getCastState();
  }

  @Implementation
  protected @ClassName(SESSION_MANAGER) Object getSessionManager() {
    GmsCast.checkMainThread();
    ClassLoader loader =
        realContext != null
            ? realContext.getClass().getClassLoader()
            : ShadowCastContext.class.getClassLoader();
    return GmsCast.getOrCreate().getSessionManager(loader);
  }

  /**
   * The selector for receivers running the app's receiver app, which the app's {@code
   * MediaRouter} lists the virtual receivers under ({@code CastMediaRoutes}).
   */
  @Implementation
  protected @ClassName(MEDIA_ROUTE_SELECTOR) Object getMergedSelector() {
    GmsCast.checkMainThread();
    ClassLoader loader =
        realContext != null
            ? realContext.getClass().getClassLoader()
            : ShadowCastContext.class.getClassLoader();
    return GmsCast.getOrCreate().getMergedSelector(loader);
  }

  @Implementation
  protected void addCastStateListener(@ClassName(CAST_STATE_LISTENER) Object listener) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().addCastStateListener(listener);
  }

  @Implementation
  protected void removeCastStateListener(@ClassName(CAST_STATE_LISTENER) Object listener) {
    GmsCast.checkMainThread();
    GmsCast.getOrCreate().removeCastStateListener(listener);
  }
}
