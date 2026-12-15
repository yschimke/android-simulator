package ee.schimke.composeai.simulator;

import android.os.Parcel;
import org.json.JSONArray;

/**
 * apksim's stand-in: a raw {@code Parcel}'s items travel only between Robolectric simulators, which
 * read them through Robolectric's own Parcel. Not on apksim.
 */
final class ParcelItems {
  private ParcelItems() {}

  static JSONArray encode(Parcel parcel) {
    throw new UnsupportedOperationException("apksim peer: raw Parcel items are not carried");
  }

  static void decode(Parcel parcel, JSONArray items) {
    throw new UnsupportedOperationException("apksim peer: raw Parcel items are not carried");
  }
}
