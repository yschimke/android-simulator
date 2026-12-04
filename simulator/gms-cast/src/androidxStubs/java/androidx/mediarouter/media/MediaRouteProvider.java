package androidx.mediarouter.media;

import android.content.Context;

/** Compile-only stand-in: the APK's own androidx.mediarouter supplies the class at run time. */
public abstract class MediaRouteProvider {
  public MediaRouteProvider(Context context) {}

  public final void setDescriptor(MediaRouteProviderDescriptor descriptor) {}

  public RouteController onCreateRouteController(String routeId) {
    return null;
  }

  public abstract static class RouteController {
    public void onRelease() {}

    public void onSelect() {}

    public void onUnselect() {}

    public void onUnselect(int reason) {}

    public void onSetVolume(int volume) {}

    public void onUpdateVolume(int delta) {}
  }
}
