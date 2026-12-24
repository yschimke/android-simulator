package ee.schimke.composeai.simulator.apksim.play.maps;

import android.content.res.Configuration;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;

/** How a map is set up: the app's GoogleMapOptions, and what it changes later through the map and its UiSettings. */
final class MapSettings {
  int type = 1;
  MapCamera camera;  // to start with
  boolean zoomControls;
  boolean compass = true;
  boolean scrollGestures = true;
  boolean zoomGestures = true;
  boolean tiltGestures = true;
  boolean rotateGestures = true;
  boolean scrollDuringZoom = true;
  boolean toolbar = true;
  boolean myLocationButton = true;
  boolean levelPicker = true;
  float minZoom = MapSurface.LEAST_ZOOM;
  float maxZoom = MapSurface.MOST_ZOOM;
  LatLng.Bounds within;
  int background;
  int scheme;  // 0 light, 1 dark, 2 as the system
  boolean myLocation;
  boolean buildings = true;
  boolean indoor = true;
  boolean traffic;
  boolean transit;

  /** GoogleMapOptions. */
  static MapSettings of(SafeParcels.Fields f) {
    MapSettings s = new MapSettings();
    s.type = f.integer(4, 1) < 0 ? 1 : f.integer(4, 1);
    s.camera = MapCamera.of(f.object(5));
    s.zoomControls = flag(f, 6, s.zoomControls);
    s.compass = flag(f, 7, s.compass);
    s.scrollGestures = flag(f, 8, s.scrollGestures);
    s.zoomGestures = flag(f, 9, s.zoomGestures);
    s.tiltGestures = flag(f, 10, s.tiltGestures);
    s.rotateGestures = flag(f, 11, s.rotateGestures);
    s.toolbar = flag(f, 14, s.toolbar);
    s.minZoom = Math.max(s.minZoom, f.floating(16, s.minZoom));
    s.maxZoom = Math.min(s.maxZoom, f.floating(17, s.maxZoom));
    s.within = LatLng.Bounds.of(f.object(18));
    s.scrollDuringZoom = flag(f, 19, s.scrollDuringZoom);
    s.background = f.integer(20, 0);
    s.scheme = Math.max(0, f.integer(23, 0));
    return s;
  }

  /** Not said is -1. */
  private static boolean flag(SafeParcels.Fields f, int field, boolean absent) {
    int n = f.integer(field, -1);
    return n < 0 ? absent : n != 0;
  }

  boolean dark(Configuration c) {
    return scheme == 1 || scheme == 2 && (c.uiMode & Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES;
  }
}
