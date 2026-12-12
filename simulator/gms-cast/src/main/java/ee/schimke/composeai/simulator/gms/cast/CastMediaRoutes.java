package ee.schimke.composeai.simulator.gms.cast;

import android.content.Context;
import android.content.IntentFilter;
import android.os.Handler;
import android.os.Looper;
import androidx.mediarouter.media.MediaRouteDescriptor;
import androidx.mediarouter.media.MediaRouteProvider;
import androidx.mediarouter.media.MediaRouteProviderDescriptor;
import androidx.mediarouter.media.MediaRouteSelector;
import androidx.mediarouter.media.MediaRouter;

/**
 * The virtual Cast receivers as routes of the app's own AndroidX {@code MediaRouter}, as Play
 * services' Cast provider publishes the receivers it discovers on a device. An app that lists
 * devices itself ({@code MediaRouter.addCallback} with {@code CastContext.getMergedSelector()}),
 * or uses a {@code MediaRouteButton} or {@code MediaRouteChooserDialog}, sees each one; selecting
 * a route starts the Cast session, and unselecting it ends the session.
 *
 * <p>It goes both ways: a session the app or the {@code cast} command starts or ends selects or
 * unselects the matching route, so {@code MediaRouter.getSelectedRoute()} agrees with {@code
 * SessionManager}.
 *
 * <p>It extends the app's own {@code androidx.mediarouter} classes (only stand-ins are compiled
 * against), so it is loaded only when the app has them ({@link GmsCast#hasMediaRouter}).
 */
final class CastMediaRoutes extends MediaRouteProvider implements GmsCast.RouteBridge {

  /** {@code CastMediaControlIntent.categoryForCast}'s prefix. */
  static final String CATEGORY_CAST = "com.google.android.gms.cast.CATEGORY_CAST";

  /** Route volume steps, as the Cast provider reports them. */
  private static final int VOLUME_MAX = 20;

  private final GmsCast engine;
  private final Context context;
  private final String receiverAppId;
  private final Handler main = new Handler(Looper.getMainLooper());
  private MediaRouter router;

  private CastMediaRoutes(Context context, GmsCast engine, String receiverAppId) {
    super(context);
    this.context = context;
    this.engine = engine;
    this.receiverAppId = receiverAppId;
  }

  /** The control category the app's Cast options select receivers with. */
  static String category(String receiverAppId) {
    return CATEGORY_CAST + "/" + receiverAppId;
  }

  /** {@code CastContext.getMergedSelector()}: the receivers that run the app's receiver app. */
  static Object selector(String receiverAppId) {
    return new MediaRouteSelector.Builder().addControlCategory(category(receiverAppId)).build();
  }

  /** Adds the provider to the app's {@code MediaRouter} on the main thread. */
  static GmsCast.RouteBridge attach(Context context, GmsCast engine, String receiverAppId) {
    CastMediaRoutes routes = new CastMediaRoutes(context, engine, receiverAppId);
    routes.onMain(
        () -> {
          routes.router = MediaRouter.getInstance(context);
          routes.router.addProvider(routes);
          routes.sync();
        });
    return routes;
  }

  @Override
  public void changed() {
    onMain(this::sync);
  }

  private void onMain(Runnable task) {
    if (Looper.myLooper() == Looper.getMainLooper()) task.run();
    else main.post(task);
  }

  /** Publishes the receivers, then (once the router has them) selects the session's own. */
  private void sync() {
    if (router == null) return;
    publish();
    // MediaRouter takes a new descriptor in a message of its own: select after it.
    main.post(this::selectActive);
  }

  private void publish() {
    GmsCast.VirtualDevice active = engine.isConnected() ? engine.activeDevice() : null;
    int volume = (int) Math.round(engine.getVolume() * VOLUME_MAX);
    IntentFilter filter = new IntentFilter();
    filter.addCategory(CATEGORY_CAST);
    filter.addCategory(category(receiverAppId));
    MediaRouteProviderDescriptor.Builder descriptor = new MediaRouteProviderDescriptor.Builder();
    for (GmsCast.VirtualDevice device : engine.discoveredDevices()) {
      boolean connected = active != null && active.deviceId().equals(device.deviceId());
      descriptor.addRoute(
          new MediaRouteDescriptor.Builder(device.deviceId(), device.friendlyName())
              .setDescription(device.modelName())
              .addControlFilter(filter)
              .setPlaybackType(MediaRouter.RouteInfo.PLAYBACK_TYPE_REMOTE)
              .setDeviceType(MediaRouter.RouteInfo.DEVICE_TYPE_TV)
              .setVolumeHandling(MediaRouter.RouteInfo.PLAYBACK_VOLUME_VARIABLE)
              .setVolumeMax(VOLUME_MAX)
              .setVolume(connected ? volume : 0)
              .setConnectionState(
                  connected
                      ? MediaRouter.RouteInfo.CONNECTION_STATE_CONNECTED
                      : MediaRouter.RouteInfo.CONNECTION_STATE_DISCONNECTED)
              .setCanDisconnect(connected)
              .setEnabled(true)
              .build());
    }
    setDescriptor(descriptor.build());
  }

  /** Selects the route of the session's receiver, or the default route when there is none. */
  private void selectActive() {
    GmsCast.VirtualDevice active = engine.isConnected() ? engine.activeDevice() : null;
    MediaRouter.RouteInfo selected = router.getSelectedRoute();
    if (active != null) {
      MediaRouter.RouteInfo route = routeFor(active.deviceId());
      if (route != null && route != selected) route.select();
    } else if (isOurs(selected)) {
      router.getDefaultRoute().select();
    }
  }

  private MediaRouter.RouteInfo routeFor(String deviceId) {
    for (MediaRouter.RouteInfo route : router.getRoutes()) {
      // A route's id is its provider's component and the descriptor id, joined by ':'.
      if (isOurs(route) && route.getId().endsWith(":" + deviceId)) return route;
    }
    return null;
  }

  private boolean isOurs(MediaRouter.RouteInfo route) {
    return route != null
        && route.getProvider() != null
        && route.getProvider().getProviderInstance() == this;
  }

  @Override
  public RouteController onCreateRouteController(String routeId) {
    return new Controller(routeId);
  }

  /** One receiver's route: selecting it connects, unselecting it disconnects. */
  private final class Controller extends RouteController {
    private final String deviceId;

    Controller(String deviceId) {
      this.deviceId = deviceId;
    }

    private boolean isActive() {
      GmsCast.VirtualDevice active = engine.activeDevice();
      return engine.isConnected() && active != null && active.deviceId().equals(deviceId);
    }

    @Override
    public void onSelect() {
      if (isActive()) return;
      try {
        engine.connect(deviceId, context.getClassLoader());
      } catch (RuntimeException removed) {
        // The receiver went away between publishing and selecting: the router reselects.
      }
    }

    @Override
    public void onUnselect(int reason) {
      if (!isActive()) return;
      engine.disconnect(reason == MediaRouter.UNSELECT_REASON_STOPPED, context.getClassLoader());
    }

    @Override
    public void onSetVolume(int volume) {
      if (isActive()) engine.setVolume(volume / (double) VOLUME_MAX);
    }

    @Override
    public void onUpdateVolume(int delta) {
      if (isActive()) engine.setVolume(engine.getVolume() + delta / (double) VOLUME_MAX);
    }
  }
}
