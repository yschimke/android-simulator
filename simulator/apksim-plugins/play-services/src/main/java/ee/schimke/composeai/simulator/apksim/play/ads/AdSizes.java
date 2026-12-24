package ee.schimke.composeai.simulator.apksim.play.ads;

import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;

/** The size a banner is asked for (AdSizeParcel), as it came, and read again for the client. */
final class AdSizes {
  private static final int INLINE = 15;
  private static final int INLINE_HEIGHT = 250;

  final String name;
  final int height;  // in dp, as the width
  final int heightPixels;
  final int width;
  final int widthPixels;
  private final boolean[] flags = new boolean[17];  // by the number of the field

  AdSizes(SafeParcels.Fields f) {
    name = f.string(2);
    int asked = f.integer(3, 0);
    int askedPixels = f.integer(4, 0);
    // An inline adaptive banner comes with the most it may take, often the screen's height: an ad is lower than that.
    boolean lower = f.integer(INLINE, 0) != 0 && asked > INLINE_HEIGHT;
    height = lower ? INLINE_HEIGHT : asked;
    heightPixels = lower ? Math.round((float) askedPixels * INLINE_HEIGHT / asked) : askedPixels;
    width = f.integer(6, 0);
    widthPixels = f.integer(7, 0);
    for (int i = 5; i < flags.length; i++) if (i == 5 || i > 8) flags[i] = f.integer(i, 0) != 0;
  }

  void write(Parcel p) {
    p.writeInt(1);
    int size = SafeParcels.beginSafeParcel(p);
    SafeParcels.writeStringField(p, 2, name);
    SafeParcels.writeIntField(p, 3, height);
    SafeParcels.writeIntField(p, 4, heightPixels);
    SafeParcels.writeIntField(p, 6, width);
    SafeParcels.writeIntField(p, 7, widthPixels);
    for (int i = 5; i < flags.length; i++) if (i == 5 || i > 8) SafeParcels.writeBoolField(p, i, flags[i]);
    SafeParcels.finishSafeParcel(p, size);
  }
}
