package ee.schimke.composeai.simulator.apksim.play.maps;

import android.app.Application;
import android.content.ComponentName;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.PlayServices;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * Google Maps. The client loads the map itself from Play services' package, by the name of
 * {@link com.google.android.gms.maps.internal.CreatorImpl}.
 */
public final class Maps {
  private static final String USAGE = "usage: map | map camera LAT,LNG [ZOOM] | map tap LAT,LNG | map marker TITLE | map window TITLE";
  private static final List<WeakReference<MapSurface>> surfaces = new ArrayList<>();

  private Maps() {}

  public static void install(PluginContext context) {
    Application app = context.application();
    synchronized (surfaces) {
      surfaces.clear();
    }
    GmsPackages.install(app, new ComponentName(GmsPackages.GMS, "com.google.android.gms.maps.apksim.NoService"), "ee.schimke.composeai.simulator.maps.NONE");
    PlayServices.command("map", Maps::command);
  }

  static void shown(MapSurface surface, boolean shown) {
    synchronized (surfaces) {
      surfaces.removeIf(s -> s.get() == null || s.get() == surface);
      if (shown) surfaces.add(new WeakReference<>(surface));
    }
  }

  /** The {@code map} command: the map shown last, what is on it, and taps by place or title instead of by pixel. */
  private static String command(String[] a) {
    MapSurface map;
    synchronized (surfaces) {
      map = surfaces.isEmpty() ? null : surfaces.get(surfaces.size() - 1).get();
    }
    if (map == null) return "error: no map is shown";
    if (a.length == 1) return map.describe();
    String rest = a.length < 3 ? "" : String.join(" ", java.util.Arrays.copyOfRange(a, 2, a.length));
    try {
      switch (a[1]) {
        case "camera", "tap" -> {
          boolean tap = a[1].equals("tap");
          if (a.length < 3 || a.length > (tap ? 3 : 4)) return USAGE;
          String[] at = a[2].split(",");
          if (at.length != 2) return USAGE;
          LatLng place = new LatLng(Double.parseDouble(at[0]), Double.parseDouble(at[1]));
          if (tap) {
            float[] p = map.toScreen(place);
            if (p[0] < 0 || p[1] < 0 || p[0] > map.getWidth() || p[1] > map.getHeight()) return "error: " + a[2] + " is not in view";
            map.tapped(p[0], p[1]);
          } else {
            MapCamera now = map.camera();
            map.move(now.at(place).zoomed(a.length == 4 ? Float.parseFloat(a[3]) : now.zoom()), MapSurface.DEVELOPER);
          }
        }
        case "marker", "window" -> {
          MapOverlay.Marker marker = map.marker(rest);
          if (marker == null) return "error: no marker " + rest;
          if (a[1].equals("marker")) {
            map.tapped(marker);
          } else {
            if (!marker.windowShown()) return "error: " + rest + " shows no info window";
            map.windowTapped(marker);
          }
        }
        default -> {
          return USAGE;
        }
      }
      return "ok";
    } catch (NumberFormatException e) {
      return USAGE;
    }
  }
}
