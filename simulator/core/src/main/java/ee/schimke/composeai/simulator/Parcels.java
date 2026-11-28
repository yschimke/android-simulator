package ee.schimke.composeai.simulator;

import android.os.Parcel;
import android.os.Parcelable;
import java.util.Base64;

/**
 * Parcelables as text, for what crosses between the device's apps over the {@link DeviceBus}: an
 * intent with its extras, a {@code ContentValues}, a {@code Bundle}. Marshalled as the binder
 * marshals them, so values keep their types; a custom {@code Parcelable} in an extra unparcels in
 * the receiving app only if that app has its class, as on a device. A binder inside (a {@code
 * Messenger} in the extras) reaches the app it came from ({@link BinderParcels}).
 */
final class Parcels {

  static String encode(Parcelable value) {
    Parcel parcel = Parcel.obtain();
    try {
      value.writeToParcel(parcel, 0);
      byte[] bytes;
      try {
        bytes = parcel.marshall();
      } catch (Error | RuntimeException e) {
        // A binder inside (a Messenger in the extras): it reaches the app it came from.
        bytes = BinderParcels.marshall(parcel);
      }
      return Base64.getEncoder().encodeToString(bytes);
    } finally {
      parcel.recycle();
    }
  }

  /** [text] from {@link #encode}, or null for null. */
  static <T> T decode(String text, Parcelable.Creator<T> creator) {
    if (text == null || text.isEmpty()) return null;
    byte[] bytes = Base64.getDecoder().decode(text);
    Parcel parcel = Parcel.obtain();
    try {
      BinderParcels.unmarshall(parcel, bytes);
      return creator.createFromParcel(parcel);
    } finally {
      parcel.recycle();
    }
  }

  private Parcels() {}
}
