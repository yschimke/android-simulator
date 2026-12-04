package androidx.mediarouter.media;

import android.content.Context;
import java.util.List;

/** Compile-only stand-in: the APK's own androidx.mediarouter supplies the class at run time. */
public final class MediaRouter {
  public static final int UNSELECT_REASON_STOPPED = 2;

  public static MediaRouter getInstance(Context context) {
    return null;
  }

  public void addProvider(MediaRouteProvider provider) {}

  public List<RouteInfo> getRoutes() {
    return null;
  }

  public RouteInfo getDefaultRoute() {
    return null;
  }

  public RouteInfo getSelectedRoute() {
    return null;
  }

  public void selectRoute(RouteInfo route) {}

  public static class RouteInfo {
    public static final int CONNECTION_STATE_DISCONNECTED = 0;
    public static final int CONNECTION_STATE_CONNECTED = 2;
    public static final int PLAYBACK_TYPE_REMOTE = 1;
    public static final int DEVICE_TYPE_TV = 1;
    public static final int PLAYBACK_VOLUME_VARIABLE = 1;

    public String getId() {
      return null;
    }

    public ProviderInfo getProvider() {
      return null;
    }

    public void select() {}
  }

  public static final class ProviderInfo {
    public MediaRouteProvider getProviderInstance() {
      return null;
    }
  }
}
