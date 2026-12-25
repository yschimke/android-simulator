package ee.schimke.composeai.simulator.apksim.play.maps;

import android.os.Parcel;
import android.os.Parcelable;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.ArrayList;
import java.util.List;

/** A place, and its form in the client's Parcels. */
record LatLng(double lat, double lng) {
  LatLng {
    lat = Math.max(-90, Math.min(90, lat));
    lng = lng >= -180 && lng < 180 ? lng : ((lng - 180) % 360 + 360) % 360 - 180;
  }

  static LatLng of(SafeParcels.Fields f) {
    return f == null ? null : new LatLng(f.doubled(2, 0), f.doubled(3, 0));
  }

  static LatLng read(Parcel p) {
    return of(SafeParcels.readArgument(p));
  }

  static List<LatLng> of(List<SafeParcels.Fields> all) {
    List<LatLng> out = new ArrayList<>();
    for (SafeParcels.Fields f : all) out.add(of(f));
    return out;
  }

  /** A typed list, as an argument of its own. */
  static List<LatLng> readList(Parcel p) {
    List<LatLng> out = new ArrayList<>();
    int n = p.readInt();
    for (int i = 0; i < n; i++) out.add(read(p));
    return out;
  }

  /** The client's own LatLngs, as an untyped list hands them over. */
  static List<LatLng> ofObjects(List<?> objects) {
    List<LatLng> out = new ArrayList<>();
    for (Object o : objects) out.add(of(fields((Parcelable) o)));
    return out;
  }

  /** What an object of the client's says of itself. */
  static SafeParcels.Fields fields(Parcelable object) {
    Parcel p = Parcel.obtain();  // not recycled: the fields are read from it later
    object.writeToParcel(p, 0);
    p.setDataPosition(0);
    return SafeParcels.read(p);
  }

  void writeObject(Parcel p) {
    int at = SafeParcels.beginSafeParcel(p);
    writeDouble(p, 2, lat);
    writeDouble(p, 3, lng);
    SafeParcels.finishSafeParcel(p, at);
  }

  void write(Parcel p) {
    p.writeInt(1);
    writeObject(p);
  }

  static void writeList(Parcel p, List<LatLng> all) {
    p.writeInt(all.size());
    for (LatLng l : all) l.write(p);
  }

  private static void writeDouble(Parcel p, int field, double value) {
    int at = SafeParcels.beginField(p, field);
    p.writeDouble(value);
    SafeParcels.finishField(p, at);
  }

  /** Two corners. One whose east is west of its west goes over the date line. */
  record Bounds(LatLng southwest, LatLng northeast) {
    static Bounds of(SafeParcels.Fields f) {
      return f == null ? null : new Bounds(LatLng.of(f.object(2)), LatLng.of(f.object(3)));
    }

    static Bounds read(Parcel p) {
      return of(SafeParcels.readArgument(p));
    }

    double width() {
      double w = northeast.lng - southwest.lng;
      return w < 0 ? w + 360 : w;
    }

    LatLng center() {
      double y = (MapCamera.y(southwest.lat) + MapCamera.y(northeast.lat)) / 2;
      return new LatLng(MapCamera.lat(y), southwest.lng + width() / 2);
    }

    LatLng nearest(LatLng p) {
      double lat = Math.max(southwest.lat, Math.min(northeast.lat, p.lat));
      double east = ((p.lng - southwest.lng) % 360 + 360) % 360;
      if (east <= width()) return new LatLng(lat, p.lng);
      return new LatLng(lat, east - width() < 360 - east ? northeast.lng : southwest.lng);
    }

    void writeObject(Parcel p) {
      int at = SafeParcels.beginSafeParcel(p);
      SafeParcels.writeParcelableField(p, 2, southwest::writeObject);
      SafeParcels.writeParcelableField(p, 3, northeast::writeObject);
      SafeParcels.finishSafeParcel(p, at);
    }
  }
}
