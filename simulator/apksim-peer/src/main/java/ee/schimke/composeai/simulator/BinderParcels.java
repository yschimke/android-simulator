package ee.schimke.composeai.simulator;

import android.os.IBinder;
import android.os.Parcel;
import org.json.JSONObject;

/**
 * apksim's stand-in. A binder in a Data Layer value is a reference only Robolectric simulators on
 * one device bus resolve: not on apksim. A Parcel's bytes are ART's own.
 */
final class BinderParcels {
  private BinderParcels() {}

  static JSONObject ref(IBinder binder) {
    throw new UnsupportedOperationException("apksim peer: binders are not carried");
  }

  static IBinder binder(JSONObject ref) {
    throw new UnsupportedOperationException("apksim peer: binders are not carried");
  }

  static byte[] marshall(Parcel parcel) {
    return parcel.marshall();
  }

  static void unmarshall(Parcel parcel, byte[] bytes) {
    parcel.unmarshall(bytes, 0, bytes.length);
    parcel.setDataPosition(0);
  }
}
