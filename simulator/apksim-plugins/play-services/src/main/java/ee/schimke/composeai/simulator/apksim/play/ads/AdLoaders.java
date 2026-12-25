package ee.schimke.composeai.simulator.apksim.play.ads;

import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;

/** An AdLoader and its builder. It has native ads; one that asks only for another kind gets "no fill". */
final class AdLoaders extends ModuleBinder {
  private static final String LISTENER = AdsCreator.CLIENT + "IAdListener";
  private static final String NATIVE_LOADED = "com.google.android.gms.ads.internal.formats.client.IOnUnifiedNativeAdLoadedListener";
  private static final int LOADED = 4;
  private static final int FAILED = 8;
  /** The most that one request gets, as on a device. */
  private static final int MOST = 5;

  private final Context context;
  private final String unit;
  private IBinder listener;
  private IBinder nativeAds;

  AdLoaders(Context context, String unit) {
    super(AdsCreator.CLIENT + "IAdLoaderBuilder");
    this.context = context;
    this.unit = unit;
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1 -> answer(reply, new Loader());
      case 2 -> listener = data.readStrongBinder();
      case 10 -> nativeAds = data.readStrongBinder();
      case 3, 4, 5, 6, 7, 8, 9, 13, 14, 15 -> {}  // who gets the other kinds of ad, and options
      default -> {
        return false;
      }
    }
    return true;
  }

  private final class Loader extends ModuleBinder {
    private int loading;  // the ads still to come

    Loader() {
      super(AdsCreator.CLIENT + "IAdLoader");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 1 -> load(1);
        case 2, 4 -> answer(reply, (String) null);
        case 3 -> answer(reply, loading > 0);
        case 5 -> {
          SafeParcels.readArgument(data);
          load(Math.min(Math.max(data.readInt(), 1), MOST));
        }
        default -> {
          return false;
        }
      }
      return true;
    }

    private void load(int count) {
      loading += count;
      new Handler(Looper.getMainLooper()).post(() -> {
        Ads.Failure said = nativeAds != null ? Ads.load("native") : Ads.failure();
        Ads.Failure failure = said == null && nativeAds == null ? Ads.Failure.NO_FILL : said;
        for (int left = count; failure == null && left > 0; left--) {
          loading--;
          NativeTestAd ad = new NativeTestAd(context, unit, listener);
          send(nativeAds, NATIVE_LOADED, 1, p -> p.writeStrongBinder(ad));
          if (listener != null) send(listener, LISTENER, LOADED, p -> {});
        }
        if (failure == null) return;
        loading -= count;
        if (listener == null) return;
        if (said == null) System.err.println("[apksim] ads: " + unit + " asks for no native ad, and has no fill");
        send(listener, LISTENER, FAILED, p -> Ads.writeError(p, failure.code, failure.message));
      });
    }
  }
}
