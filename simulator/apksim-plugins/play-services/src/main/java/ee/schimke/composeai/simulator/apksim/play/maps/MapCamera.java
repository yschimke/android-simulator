package ee.schimke.composeai.simulator.apksim.play.maps;

import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;

/**
 * Where a map looks. The world is a Mercator square, from 0 to 1 each way, and 256 dp wide at zoom 0, as Google's. The
 * tilt is kept and told, not drawn.
 */
record MapCamera(LatLng target, float zoom, float tilt, float bearing) {
  static final int TILE_DP = 256;

  static MapCamera of(SafeParcels.Fields f) {
    return f == null ? null : new MapCamera(LatLng.of(f.object(2)), f.floating(3, 0), f.floating(4, 0), f.floating(5, 0));
  }

  MapCamera at(LatLng place) {
    return new MapCamera(place, zoom, tilt, bearing);
  }

  MapCamera zoomed(float to) {
    return new MapCamera(target, to, tilt, bearing);
  }

  static double x(double lng) {
    return (lng + 180) / 360;
  }

  static double y(double lat) {
    double sin = Math.sin(Math.toRadians(Math.max(-85.05112878, Math.min(85.05112878, lat))));
    return 0.5 - Math.log((1 + sin) / (1 - sin)) / (4 * Math.PI);
  }

  static double lng(double x) {
    return x * 360 - 180;
  }

  static double lat(double y) {
    return Math.toDegrees(Math.atan(Math.sinh(Math.PI * (1 - 2 * Math.max(0, Math.min(1, y))))));
  }

  /** On the way to another, the short way round. */
  MapCamera between(MapCamera to, float part) {
    double dx = x(to.target.lng()) - x(target.lng());
    dx -= Math.rint(dx);
    double cx = x(target.lng()) + dx * part;
    double cy = y(target.lat()) + (y(to.target.lat()) - y(target.lat())) * part;
    float turn = ((to.bearing - bearing) % 360 + 540) % 360 - 180;
    return part >= 1 ? to : new MapCamera(new LatLng(lat(cy), lng(cx)), zoom + (to.zoom - zoom) * part,
        tilt + (to.tilt - tilt) * part, (bearing + turn * part + 360) % 360);
  }

  void write(Parcel p) {
    p.writeInt(1);
    int at = SafeParcels.beginSafeParcel(p);
    SafeParcels.writeParcelableField(p, 2, target::writeObject);
    float[] rest = {zoom, tilt, bearing};
    for (int i = 0; i < rest.length; i++) {
      int field = SafeParcels.beginField(p, 3 + i);
      p.writeFloat(rest[i]);
      SafeParcels.finishField(p, field);
    }
    SafeParcels.finishSafeParcel(p, at);
  }
}
