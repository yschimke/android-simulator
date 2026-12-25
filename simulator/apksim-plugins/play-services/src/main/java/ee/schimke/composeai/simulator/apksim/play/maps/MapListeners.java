package ee.schimke.composeai.simulator.apksim.play.maps;

import android.location.Location;
import android.os.IBinder;
import android.os.Parcel;
import android.view.View;
import java.util.HashMap;
import java.util.Map;

/** The app's listeners, by the number of the call that sets them. */
final class MapListeners {
  static final int MAP_CLICK = 28;
  static final int MAP_LONG_CLICK = 29;
  static final int WINDOW_CLICK = 32;
  static final int WINDOW_LONG_CLICK = 84;
  static final int WINDOW_CLOSE = 86;
  private static final int LOADED = 42;

  private static final Map<Integer, String> NAMES = Map.ofEntries(Map.entry(27, "IOnCameraChangeListener"),
      Map.entry(MAP_CLICK, "IOnMapClickListener"), Map.entry(MAP_LONG_CLICK, "IOnMapLongClickListener"),
      Map.entry(30, "IOnMarkerClickListener"), Map.entry(31, "IOnMarkerDragListener"), Map.entry(WINDOW_CLICK, "IOnInfoWindowClickListener"),
      Map.entry(33, "IInfoWindowAdapter"), Map.entry(36, "IOnMyLocationChangeListener"), Map.entry(37, "IOnMyLocationButtonClickListener"),
      Map.entry(LOADED, "IOnMapLoadedCallback"), Map.entry(45, "IOnIndoorStateChangeListener"), Map.entry(80, "IOnPoiClickListener"),
      Map.entry(83, "IOnGroundOverlayClickListener"), Map.entry(WINDOW_LONG_CLICK, "IOnInfoWindowLongClickListener"),
      Map.entry(85, "IOnPolygonClickListener"), Map.entry(WINDOW_CLOSE, "IOnInfoWindowCloseListener"), Map.entry(87, "IOnPolylineClickListener"),
      Map.entry(89, "IOnCircleClickListener"), Map.entry(96, "IOnCameraMoveStartedListener"), Map.entry(97, "IOnCameraMoveListener"),
      Map.entry(98, "IOnCameraMoveCanceledListener"), Map.entry(99, "IOnCameraIdleListener"), Map.entry(107, "IOnMyLocationClickListener"));

  private final Map<Integer, IBinder> set = new HashMap<>();

  /** False for a call that sets none. */
  boolean set(int call, Parcel data) {
    if (!NAMES.containsKey(call)) return false;
    IBinder listener = data.readStrongBinder();
    if (listener == null) set.remove(call);
    else set.put(call, listener);
    return true;
  }

  private <T> T ask(int call, int code, java.util.function.Consumer<Parcel> arguments, java.util.function.Function<Parcel, T> answer, T absent) {
    IBinder listener = set.get(call);
    return listener == null ? absent : MapsBinder.ask(listener, NAMES.get(call), code, arguments, answer);
  }

  /** Whether there was one. */
  private boolean tell(int call, int code, java.util.function.Consumer<Parcel> arguments) {
    return ask(call, code, arguments, r -> true, false);
  }

  void moveStarted(int why) {
    tell(96, 1, p -> p.writeInt(why));
  }

  void moved() {
    tell(97, 1, p -> {});
  }

  void moveCanceled() {
    tell(98, 1, p -> {});
  }

  void idle(MapCamera at) {
    tell(27, 1, at::write);
    tell(99, 1, p -> {});
  }

  boolean awaitsLoaded() {
    return set.containsKey(LOADED);
  }

  /** Once. */
  void loaded() {
    IBinder callback = set.remove(LOADED);
    if (callback != null) MapsBinder.ask(callback, NAMES.get(LOADED), 1, p -> {}, r -> true);
  }

  void onPlace(int call, LatLng at) {
    tell(call, 1, at::write);
  }

  void onMarker(int call, MapOverlay.Marker m) {
    tell(call, 1, p -> p.writeStrongBinder(m));
  }

  /** Whether the app has done all there is to do. */
  boolean markerClick(MapOverlay.Marker m) {
    return ask(30, 1, p -> p.writeStrongBinder(m), r -> r.readInt() != 0, false);
  }

  /** 1 as it starts, 2 on the way, 3 at the end. */
  void drag(int step, MapOverlay.Marker m) {
    tell(31, step, p -> p.writeStrongBinder(m));
  }

  void onShape(MapOverlay o) {
    int call = o instanceof MapOverlay.Polygon ? 85 : o instanceof MapOverlay.Polyline ? 87 : o instanceof MapOverlay.Circle ? 89 : 83;
    tell(call, 1, p -> p.writeStrongBinder(o));
  }

  boolean locationButton() {
    return ask(37, 1, p -> {}, r -> r.readInt() != 0, false);
  }

  boolean onLocation(Location at) {
    return tell(107, 1, p -> {
      p.writeInt(1);
      at.writeToParcel(p, 0);
    });
  }

  void locationChanged(Location at) {
    tell(36, 1, p -> p.writeStrongBinder(MapsBinder.wrap(at)));
  }

  /** The app's info window: 1 the whole of it, 2 what goes into the usual one. */
  View window(MapOverlay.Marker m, int code) {
    return ask(33, code, p -> p.writeStrongBinder(m), r -> (View) MapsBinder.unwrap(r.readStrongBinder()), null);
  }
}
