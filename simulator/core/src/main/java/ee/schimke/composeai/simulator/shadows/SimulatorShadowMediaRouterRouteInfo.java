package ee.schimke.composeai.simulator.shadows;

import android.app.Application;
import android.media.AudioManager;
import android.media.MediaRouter;
import org.robolectric.RuntimeEnvironment;
import org.robolectric.annotation.Implementation;
import org.robolectric.annotation.Implements;
import org.robolectric.annotation.RealObject;
import org.robolectric.shadow.api.Shadow;
import org.robolectric.util.ReflectionHelpers.ClassParameter;

/**
 * Wires local {@link MediaRouter.RouteInfo} volume queries and adjustments to {@link AudioManager}.
 *
 * <p>AOSP's {@code MediaRouter.RouteInfo} delegates {@code PLAYBACK_TYPE_LOCAL} volume calls to the
 * hidden {@code IAudioService} binder interface, which in Robolectric is a no-op proxy that returns
 * {@code 0} for {@code getStreamMaxVolume} and drops {@code setStreamVolumeWithAttribution}. That
 * left AndroidX {@code MediaRouter} and Wear volume controllers (Horologist's {@code
 * SystemAudioRepository}) seeing {@code volumeMax == 0} and unable to adjust volume. Routing local
 * routes through {@code AudioManager} keeps {@link SimulatorShadowAudioManager}, {@link
 * ee.schimke.composeai.simulator.media.HostAudio}, and {@code MediaRouter} in sync.
 */
@Implements(MediaRouter.RouteInfo.class)
public class SimulatorShadowMediaRouterRouteInfo {

  @RealObject private MediaRouter.RouteInfo realRoute;

  @Implementation
  protected int getVolume() {
    if (realRoute.getPlaybackType() == MediaRouter.RouteInfo.PLAYBACK_TYPE_LOCAL) {
      AudioManager audio = audioManager();
      if (audio != null) {
        return audio.getStreamVolume(stream());
      }
    }
    return Shadow.directlyOn(realRoute, MediaRouter.RouteInfo.class, "getVolume");
  }

  @Implementation
  protected int getVolumeMax() {
    if (realRoute.getPlaybackType() == MediaRouter.RouteInfo.PLAYBACK_TYPE_LOCAL) {
      AudioManager audio = audioManager();
      if (audio != null) {
        return audio.getStreamMaxVolume(stream());
      }
    }
    return Shadow.directlyOn(realRoute, MediaRouter.RouteInfo.class, "getVolumeMax");
  }

  @Implementation
  protected void requestSetVolume(int volume) {
    if (realRoute.getPlaybackType() == MediaRouter.RouteInfo.PLAYBACK_TYPE_LOCAL) {
      AudioManager audio = audioManager();
      if (audio != null) {
        int s = stream();
        int max = audio.getStreamMaxVolume(s);
        int clamped = Math.max(0, Math.min(max, volume));
        audio.setStreamVolume(s, clamped, 0);
        return;
      }
    }
    Shadow.directlyOn(
        realRoute,
        MediaRouter.RouteInfo.class,
        "requestSetVolume",
        ClassParameter.from(int.class, volume));
  }

  @Implementation
  protected void requestUpdateVolume(int direction) {
    if (realRoute.getPlaybackType() == MediaRouter.RouteInfo.PLAYBACK_TYPE_LOCAL) {
      AudioManager audio = audioManager();
      if (audio != null) {
        int s = stream();
        int max = audio.getStreamMaxVolume(s);
        int cur = audio.getStreamVolume(s);
        int clamped = Math.max(0, Math.min(max, cur + direction));
        audio.setStreamVolume(s, clamped, 0);
        return;
      }
    }
    Shadow.directlyOn(
        realRoute,
        MediaRouter.RouteInfo.class,
        "requestUpdateVolume",
        ClassParameter.from(int.class, direction));
  }

  private int stream() {
    int s = realRoute.getPlaybackStream();
    return s >= 0 ? s : AudioManager.STREAM_MUSIC;
  }

  private static AudioManager audioManager() {
    Application app = RuntimeEnvironment.getApplication();
    return app == null ? null : app.getSystemService(AudioManager.class);
  }
}
