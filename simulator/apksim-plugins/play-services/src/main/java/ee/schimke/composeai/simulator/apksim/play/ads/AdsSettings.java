package ee.schimke.composeai.simulator.apksim.play.ads;

import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.ArrayList;
import java.util.List;

/** MobileAds: that it is initialized, and the settings the app may ask for again. */
final class AdsSettings extends ModuleBinder {
  static final AdsSettings THE = new AdsSettings();
  private static final String INITIALIZED = "com.google.android.gms.ads.internal.initialization.IInitializationCallback";

  private static final String INSPECTOR = AdsCreator.CLIENT + "IOnAdInspectorClosedListener";

  private final List<IBinder> waiting = new ArrayList<>();
  private float volume = 1;
  private boolean muted;

  private AdsSettings() {
    super(AdsCreator.CLIENT + "IMobileAdsSettingManager");
  }

  @Override
  public synchronized boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1 -> new Handler(Looper.getMainLooper()).post(this::initialized);
      case 2 -> volume = data.readFloat();
      case 4 -> muted = data.readInt() != 0;
      case 5, 6, 10, 11, 14, 15, 17, 18, 19 -> {}  // the debug menu, adapters, what the app says of its users
      case 7 -> answer(reply, volume);
      case 8 -> answer(reply, muted);
      case 9 -> answer(reply, "apksim");
      case 12 -> waiting.add(data.readStrongBinder());
      case 13 -> {
        reply.writeNoException();
        writeStatus(reply);
      }
      case 16 -> {  // the ad inspector, which has nothing to show: closed at once, without an error
        IBinder closed = data.readStrongBinder();
        if (closed != null) new Handler(Looper.getMainLooper()).post(() -> send(closed, INSPECTOR, 1, p -> p.writeInt(0)));
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  private void initialized() {
    List<IBinder> told;
    synchronized (this) {
      told = List.copyOf(waiting);
      waiting.clear();
    }
    Ads.initialized();
    for (IBinder b : told) send(b, INITIALIZED, 1, AdsSettings::writeStatus);
  }

  /** A list of one AdapterStatus: Google's own, ready. */
  private static void writeStatus(Parcel p) {
    p.writeInt(1);
    p.writeInt(1);
    int status = SafeParcels.beginSafeParcel(p);
    SafeParcels.writeStringField(p, 1, "com.google.android.gms.ads.MobileAds");
    SafeParcels.writeBoolField(p, 2, true);
    SafeParcels.writeIntField(p, 3, 0);
    SafeParcels.writeStringField(p, 4, "");
    SafeParcels.finishSafeParcel(p, status);
  }
}
