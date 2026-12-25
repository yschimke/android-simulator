package ee.schimke.composeai.simulator.apksim.play.maps;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.view.LayoutInflater;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.io.IOException;
import java.io.InputStream;
import java.util.Locale;

/** Where the maps client begins: it makes the maps, the camera updates and the pictures for markers. */
public class MapsCreator extends MapsBinder {
  protected MapsCreator() {
    super(MAPS + "ICreator");
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 2 -> answer(reply, new Holder(true, (Context) unwrap(data.readStrongBinder()), null));  // for a fragment
      case 3 -> {
        Context context = (Context) unwrap(data.readStrongBinder());
        answer(reply, new Holder(false, context, SafeParcels.readArgument(data)));
      }
      case 4 -> answer(reply, new Updates());
      case 5 -> answer(reply, new Icons());
      case 6, 10, 11, 12 -> {}  // resources, a log, native code to load early
      case 9 -> answer(reply, 2);  // the latest renderer
      case 7, 8 -> throw new UnsupportedOperationException("apksim has no Street View");
      default -> {
        return false;
      }
    }
    return true;
  }

  /** A MapView's or a fragment's half of the map: IMapViewDelegate or IMapFragmentDelegate, and its life. */
  private static final class Holder extends MapsBinder {
    /** One of the few names the client carries over in a saved state. */
    private static final String CAMERA = "position";

    private final boolean fragment;
    private Context context;
    private MapSettings options;  // null for none
    private String saved;
    private GoogleMapBinder map;
    private MapSurface surface;

    Holder(boolean fragment, Context context, SafeParcels.Fields options) {
      super(MAPS + (fragment ? "IMapFragmentDelegate" : "IMapViewDelegate"));
      this.fragment = fragment;
      this.context = context;
      this.options = options == null ? null : MapSettings.of(options);
    }

    private GoogleMapBinder map() {
      if (map != null) return map;
      surface = new MapSurface(context, options == null ? new MapSettings() : options);
      map = new GoogleMapBinder(surface);
      if (saved != null) {
        String[] n = saved.split(",");
        surface.move(new MapCamera(new LatLng(Double.parseDouble(n[0]), Double.parseDouble(n[1])), Float.parseFloat(n[2]),
            Float.parseFloat(n[3]), Float.parseFloat(n[4])), MapSurface.DEVELOPER);
      }
      return map;
    }

    /** What the client hands over of an earlier map, and a fragment's options. */
    private void restore(Bundle state) {
      if (state == null) return;
      state.setClassLoader(context.getClassLoader());
      if (state.getString(CAMERA) != null) saved = state.getString(CAMERA);
      Bundle ofMap = state.getBundle("map_state");
      if (ofMap == null) return;
      ofMap.setClassLoader(context.getClassLoader());
      Parcelable given = ofMap.getParcelable("MapOptions");
      if (given != null && options == null) options = MapSettings.of(LatLng.fields(given));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      // The fragment's calls are the view's, moved by those only it has.
      int same = !fragment ? code : switch (code) {
        case 3, 5, 6, 8, 9 -> code == 3 ? 2 : code - 2 - (code >= 8 ? 1 : 0);
        case 10 -> 7;
        case 12 -> 9;
        case 13, 14, 15, 16 -> code - 3;
        case 1 -> 1;
        default -> -code;
      };
      switch (same) {
        case 1 -> answer(reply, map());
        case 2 -> restore(bundle(data));
        case 3 -> {
          if (made()) map.listen(surface.settings.myLocation);
        }
        case 4 -> {
          if (made()) map.listen(false);
        }
        case 5 -> {
          if (made()) surface.close();
        }
        case 7 -> {
          Bundle state = bundle(data);
          if (state != null && made()) state.putString(CAMERA, position());
          reply.writeNoException();
          reply.writeInt(state == null ? 0 : 1);
          if (state != null) state.writeToParcel(reply, 0);
        }
        case 8 -> {
          map();
          answer(reply, wrap(surface));
        }
        case 9 -> GoogleMapBinder.ready(map(), data.readStrongBinder());
        case 6, 10, 11, 12, 13 -> {}
        case -2 -> {  // onInflate
          context = (Context) unwrap(data.readStrongBinder());
          SafeParcels.Fields f = SafeParcels.readArgument(data);
          if (f != null) options = MapSettings.of(f);
        }
        case -4 -> {  // onCreateView
          LayoutInflater inflater = (LayoutInflater) unwrap(data.readStrongBinder());
          data.readStrongBinder();
          restore(bundle(data));
          if (map == null) context = inflater.getContext();
          map();
          if (surface.getParent() instanceof android.view.ViewGroup old) old.removeView(surface);
          answer(reply, wrap(surface));
        }
        case -7 -> {  // onDestroyView: the next view has a map of its own, which looks where this one did
          if (made()) {
            saved = position();
            map.listen(false);
            surface.close();
            map = null;
            surface = null;
          }
        }
        case -11 -> answer(reply, map != null);
        default -> {
          return false;
        }
      }
      return true;
    }

    private String position() {
      MapCamera c = surface.camera();
      return String.format(Locale.ROOT, "%.7f,%.7f,%f,%f,%f", c.target().lat(), c.target().lng(), c.zoom(), c.tilt(), c.bearing());
    }

    private boolean made() {
      return map != null;
    }

    private Bundle bundle(Parcel data) {
      return data.readInt() == 0 ? null : data.readBundle(context.getClassLoader());
    }
  }

  private static final class Updates extends MapsBinder {
    Updates() {
      super(MAPS + "ICameraUpdateFactoryDelegate");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      MapSurface.Update u;
      switch (code) {
        case 1 -> u = m -> m.camera().zoomed(m.camera().zoom() + 1);
        case 2 -> u = m -> m.camera().zoomed(m.camera().zoom() - 1);
        case 3 -> {
          float x = data.readFloat();
          float y = data.readFloat();
          u = m -> m.scrolled(x, y);
        }
        case 4 -> {
          float zoom = data.readFloat();
          u = m -> m.camera().zoomed(zoom);
        }
        case 5 -> {
          float by = data.readFloat();
          u = m -> m.camera().zoomed(m.camera().zoom() + by);
        }
        case 6 -> {
          float by = data.readFloat();
          int x = data.readInt();
          int y = data.readInt();
          u = m -> m.zoomedAt(m.camera().zoom() + by, x, y);
        }
        case 7 -> {
          MapCamera to = MapCamera.of(SafeParcels.readArgument(data));
          u = m -> to;
        }
        case 8 -> {
          LatLng at = LatLng.read(data);
          u = m -> m.camera().at(at);
        }
        case 9 -> {
          LatLng at = LatLng.read(data);
          float zoom = data.readFloat();
          u = m -> m.camera().at(at).zoomed(zoom);
        }
        case 10, 11 -> {
          LatLng.Bounds bounds = LatLng.Bounds.read(data);
          int w = code == 11 ? data.readInt() : 0;
          int h = code == 11 ? data.readInt() : 0;
          int margin = data.readInt();
          u = m -> m.fitting(bounds, w, h, margin);
        }
        default -> {
          return false;
        }
      }
      return answer(reply, wrap(u));
    }
  }

  private static final class Icons extends MapsBinder {
    Icons() {
      super(MODEL + "IBitmapDescriptorFactoryDelegate");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      MapOverlay.MapIcon icon;
      switch (code) {
        case 1 -> {
          int id = data.readInt();
          icon = new MapOverlay.MapIcon(0, c -> BitmapFactory.decodeResource(c.getResources(), id));
        }
        case 2 -> {
          String name = data.readString();
          icon = new MapOverlay.MapIcon(0, c -> read(() -> c.getAssets().open(name)));
        }
        case 3 -> {
          String name = data.readString();
          icon = new MapOverlay.MapIcon(0, c -> read(() -> c.openFileInput(name)));
        }
        case 4 -> icon = new MapOverlay.MapIcon(0, null);
        case 5 -> icon = new MapOverlay.MapIcon(data.readFloat(), null);
        case 6 -> {
          Bitmap b = data.readInt() == 0 ? null : Bitmap.CREATOR.createFromParcel(data);
          icon = new MapOverlay.MapIcon(0, c -> b);
        }
        case 7 -> {
          String path = data.readString();
          icon = new MapOverlay.MapIcon(0, c -> BitmapFactory.decodeFile(path));
        }
        case 8 -> {
          float[] hsv = new float[3];
          SafeParcels.Fields pin = SafeParcels.readArgument(data);
          android.graphics.Color.colorToHSV(pin == null ? 0 : pin.integer(2, 0xFFEA4335), hsv);
          icon = new MapOverlay.MapIcon(hsv[0], null);
        }
        default -> {
          return false;
        }
      }
      return answer(reply, wrap(icon));
    }

    private interface Opened {
      InputStream open() throws IOException;
    }

    private static Bitmap read(Opened file) {
      try (InputStream in = file.open()) {
        return BitmapFactory.decodeStream(in);
      } catch (IOException e) {
        return null;
      }
    }
  }
}
