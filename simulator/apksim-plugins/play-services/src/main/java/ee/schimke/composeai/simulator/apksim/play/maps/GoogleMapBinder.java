package ee.schimke.composeai.simulator.apksim.play.maps;

import android.Manifest;
import android.content.Context;
import android.content.pm.PackageManager;
import android.graphics.Bitmap;
import android.graphics.Point;
import android.location.Location;
import android.location.LocationListener;
import android.location.LocationManager;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.List;

/** The app's GoogleMap: IGoogleMapDelegate over a {@link MapSurface}. */
final class GoogleMapBinder extends MapsBinder {
  private static final String LOCATIONS = "ILocationSourceDelegate";

  private final MapSurface map;
  private final MapSettings settings;
  private IBinder locationSource;
  private boolean located;  // the source, or the system, is listened to
  private final LocationListener fromSystem = this::located;

  GoogleMapBinder(MapSurface map) {
    super(MAPS + "IGoogleMapDelegate");
    this.map = map;
    this.settings = map.settings;
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    if (map.listeners.set(code, data)) {
      map.changed();  // it may wait for the map to be drawn
      return true;
    }
    switch (code) {
      case 1 -> {
        reply.writeNoException();
        map.camera().write(reply);
      }
      case 2 -> answer(reply, settings.maxZoom);
      case 3 -> answer(reply, settings.minZoom);
      case 4 -> map.move(update(data).apply(map), MapSurface.DEVELOPER);
      case 5 -> map.animate(update(data), MapSurface.DEVELOPER, 0, null);
      case 6, 7 -> {
        MapSurface.Update to = update(data);
        int ms = code == 7 ? data.readInt() : 0;
        IBinder callback = data.readStrongBinder();
        map.animate(to, MapSurface.DEVELOPER, ms,
            callback == null ? null : there -> ask(callback, "ICancelableCallback", there ? 1 : 2, p -> {}, r -> null));
      }
      case 8 -> map.stop();
      case 9 -> added(reply, new MapOverlay.Polyline(map, SafeParcels.readArgument(data)));
      case 10 -> {
        SafeParcels.Fields f = SafeParcels.readArgument(data);
        added(reply, new MapOverlay.Polygon(map, f, f.objectList(3, map.appLoader())));
      }
      case 11 -> added(reply, new MapOverlay.Marker(map, SafeParcels.readArgument(data)));
      case 12 -> added(reply, new MapOverlay.Ground(map, SafeParcels.readArgument(data)));
      case 13 -> added(reply, new MapOverlay.Tiles(map, SafeParcels.readArgument(data)));
      case 14 -> map.clear();
      case 15 -> answer(reply, settings.type);
      case 16 -> settings.type = data.readInt();
      case 17 -> answer(reply, settings.traffic);
      case 18 -> settings.traffic = data.readInt() != 0;
      case 19 -> answer(reply, settings.indoor);
      case 20 -> {
        settings.indoor = data.readInt() != 0;
        answer(reply, settings.indoor);
      }
      case 21 -> answer(reply, settings.myLocation);
      case 22 -> myLocation(data.readInt() != 0);
      case 23 -> {
        Location at = map.location();
        reply.writeNoException();
        reply.writeInt(at == null ? 0 : 1);
        if (at != null) at.writeToParcel(reply, 0);
      }
      case 24 -> {
        listen(false);
        locationSource = data.readStrongBinder();
        listen(settings.myLocation);
      }
      case 25 -> answer(reply, new UiSettings());
      case 26 -> answer(reply, new Projection());
      case 35 -> added(reply, new MapOverlay.Circle(map, SafeParcels.readArgument(data)));
      case 38 -> {
        IBinder callback = data.readStrongBinder();
        Bitmap into = (Bitmap) unwrap(data.readStrongBinder());
        map.post(() -> ask(callback, "ISnapshotReadyCallback", 2, p -> p.writeStrongBinder(wrap(map.picture(into))), r -> null));
      }
      case 39 -> map.padding(data.readInt(), data.readInt(), data.readInt(), data.readInt());
      case 40 -> answer(reply, settings.buildings);
      case 41 -> settings.buildings = data.readInt() != 0;
      case 53 -> ready(this, data.readStrongBinder());
      case 61 -> map.setContentDescription(data.readString());
      case 91 -> answer(reply, true);  // a style: read, and not drawn
      case 92 -> {
        settings.minZoom = Math.max(MapSurface.LEAST_ZOOM, data.readFloat());
        map.limit();
      }
      case 93 -> {
        settings.maxZoom = Math.min(MapSurface.MOST_ZOOM, data.readFloat());
        map.limit();
      }
      case 94 -> {
        settings.minZoom = MapSurface.LEAST_ZOOM;
        settings.maxZoom = MapSurface.MOST_ZOOM;
        map.limit();
      }
      case 95 -> {
        settings.within = LatLng.Bounds.read(data);
        map.limit();
      }
      case 109 -> answer(reply, new Capabilities());
      case 113 -> settings.scheme = data.readInt();
      case 114 -> answer(reply, settings.scheme);
      case 116 -> answer(reply, settings.transit);
      case 117 -> settings.transit = data.readInt() != 0;
      case 51, 54, 55, 56, 57, 58, 60, 81, 82, 101, 102, 110, 111 -> {}  // a watermark, the view's life, and capabilities that never change
      case 44, 59, 112, 115 -> {
        return code == 59 ? answer(reply, false) : answer(reply, (IBinder) null);  // no building, no view of its own, no data layers
      }
      default -> {
        return false;
      }
    }
    if (reply == null || reply.dataSize() == 0) map.settled();  // else it only asked, or map.add has done it
    return true;
  }

  private static MapSurface.Update update(Parcel data) {
    Object update = unwrap(data.readStrongBinder());
    if (update == null) throw new NullPointerException("CameraUpdateFactory is not initialized");
    return (MapSurface.Update) update;
  }

  private void added(Parcel reply, MapOverlay o) {
    map.add(o);
    answer(reply, o);
  }

  /** Tells an OnMapReadyCallback, once the call that brought it is over. */
  static void ready(GoogleMapBinder binder, IBinder callback) {
    new android.os.Handler(Looper.getMainLooper()).post(() -> ask(callback, "IOnMapReadyCallback", 1, p -> p.writeStrongBinder(binder), r -> null));
  }

  // Where the user is

  private void myLocation(boolean on) {
    Context c = map.getContext();
    if (on && c.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED
        && c.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED) {
      throw new SecurityException("my location requires permission ACCESS_FINE_LOCATION or ACCESS_COARSE_LOCATION");
    }
    settings.myLocation = on;
    listen(on);
  }

  /** To the app's own source, or to the system's providers. */
  void listen(boolean on) {
    if (on == located) return;
    located = on;
    if (locationSource != null) {
      if (on) ask(locationSource, LOCATIONS, 1, p -> p.writeStrongBinder(new FromSource()), r -> null);
      else ask(locationSource, LOCATIONS, 2, p -> {}, r -> null);
      return;
    }
    LocationManager system = map.getContext().getSystemService(LocationManager.class);
    if (!on) {
      system.removeUpdates(fromSystem);
      return;
    }
    List<String> there = system.getProviders(true);
    for (String provider : List.of(LocationManager.FUSED_PROVIDER, LocationManager.GPS_PROVIDER, LocationManager.NETWORK_PROVIDER)) {
      if (!there.contains(provider)) continue;
      Location last = system.getLastKnownLocation(provider);
      if (last != null) located(last);
      system.requestLocationUpdates(provider, 1000, 0, fromSystem, Looper.getMainLooper());
      return;  // one: each fix comes from all of them
    }
  }

  private void located(Location at) {
    map.location(at);
    map.listeners.locationChanged(at);
  }

  private final class FromSource extends MapsBinder {
    FromSource() {
      super(MAPS + "IOnLocationChangeListener");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      if (code != 2) return false;
      if (data.readInt() != 0) located(Location.CREATOR.createFromParcel(data));
      return true;
    }
  }

  private final class UiSettings extends MapsBinder {
    UiSettings() {
      super(MAPS + "IUiSettingsDelegate");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      boolean asked = code >= 9 && code <= 15 || code == 17 || code == 19 || code == 21;
      if (asked) {
        return answer(reply, switch (code) {
          case 9 -> settings.zoomControls;
          case 10 -> settings.compass;
          case 11 -> settings.myLocationButton;
          case 12 -> settings.scrollGestures;
          case 13 -> settings.zoomGestures;
          case 14 -> settings.tiltGestures;
          case 15 -> settings.rotateGestures;
          case 17 -> settings.levelPicker;
          case 19 -> settings.toolbar;
          default -> settings.scrollDuringZoom;
        });
      }
      boolean on = data.readInt() != 0;
      switch (code) {
        case 1 -> settings.zoomControls = on;
        case 2 -> settings.compass = on;
        case 3 -> settings.myLocationButton = on;
        case 4 -> settings.scrollGestures = on;
        case 5 -> settings.zoomGestures = on;
        case 6 -> settings.tiltGestures = on;
        case 7 -> settings.rotateGestures = on;
        case 8 -> settings.scrollGestures = settings.zoomGestures = settings.tiltGestures = settings.rotateGestures = on;
        case 16 -> settings.levelPicker = on;
        case 18 -> settings.toolbar = on;
        case 20 -> settings.scrollDuringZoom = on;
        default -> {
          return false;
        }
      }
      map.settled();
      return true;
    }
  }

  private final class Projection extends MapsBinder {
    Projection() {
      super(MAPS + "IProjectionDelegate");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 1 -> {
          Point p = (Point) unwrap(data.readStrongBinder());
          answer(reply, map.fromScreen(p.x, p.y));
        }
        case 2 -> {
          float[] p = map.toScreen(LatLng.read(data));
          answer(reply, wrap(new Point(Math.round(p[0]), Math.round(p[1]))));
        }
        case 3 -> region(reply);
        default -> {
          return false;
        }
      }
      return true;
    }

    /** The corners of what the padding leaves: near is the bottom of the screen. */
    private void region(Parcel reply) {
      android.graphics.RectF r = map.unpadded();
      LatLng[] corners = {map.fromScreen(r.left, r.bottom), map.fromScreen(r.right, r.bottom), map.fromScreen(r.left, r.top),
          map.fromScreen(r.right, r.top)};
      LatLng middle = map.fromScreen(r.centerX(), r.centerY());
      double south = 90;
      double north = -90;
      double west = 0;
      double east = 0;
      for (LatLng c : corners) {
        south = Math.min(south, c.lat());
        north = Math.max(north, c.lat());
        double from = ((c.lng() - middle.lng()) % 360 + 540) % 360 - 180;
        west = Math.min(west, from);
        east = Math.max(east, from);
      }
      LatLng.Bounds bounds = new LatLng.Bounds(new LatLng(south, middle.lng() + west), new LatLng(north, middle.lng() + east));
      reply.writeNoException();
      reply.writeInt(1);
      int at = SafeParcels.beginSafeParcel(reply);
      for (int i = 0; i < corners.length; i++) SafeParcels.writeParcelableField(reply, 2 + i, corners[i]::writeObject);
      SafeParcels.writeParcelableField(reply, 6, bounds::writeObject);
      SafeParcels.finishSafeParcel(reply, at);
    }
  }

  /** Advanced markers are drawn; data-driven styling is not there. */
  private static final class Capabilities extends MapsBinder {
    Capabilities() {
      super(MODEL + "IMapCapabilitiesDelegate");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      return (code == 1 || code == 2) && answer(reply, code == 1);
    }
  }
}
