package ee.schimke.composeai.simulator.apksim.play.ads;

import android.app.Activity;
import android.content.Context;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;

/** One ad of the client's (IAdManager): a banner, an interstitial, or the loading of an app open ad. */
final class AdManager extends ModuleBinder {
  private static final String LISTENER = AdsCreator.CLIENT + "IAdListener";
  private static final String CLICKS = AdsCreator.CLIENT + "IAdClickListener";
  private static final String LOADED = AdsCreator.CLIENT + "IAdLoadCallback";
  private static final String APP_OPEN = "com.google.android.gms.ads.internal.appopen.client.";
  private static final int CLOSED = 1;
  private static final int ON_LOADED = 4;
  private static final int OPENED = 5;
  private static final int CLICKED = 6;
  private static final int IMPRESSION = 7;
  private static final int FAILED = 8;

  private final Handler main = new Handler(Looper.getMainLooper());
  private final String unit;
  private final AdScreen screen;
  private final AdBanner banner;  // null for another kind
  private AdSizes size;
  private AdResponse response;
  private IBinder listener;
  private IBinder clicks;
  private IBinder appOpen;
  private IBinder fullScreen;
  private long placement;
  private boolean loading;
  private boolean gone;

  AdManager(Context context, AdSizes size, String unit, int type) {
    super(AdsCreator.CLIENT + "IAdManager");
    this.size = size;
    this.unit = unit;
    banner = type == 1 ? new AdBanner(context, unit, size) : null;
    screen = new AdScreen(unit, AdScreen.FULL_SCREEN);
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1 -> answer(reply, wrap(banner));
      case 2 -> gone = true;
      case 3 -> answer(reply, response != null);
      case 4 -> {
        load(null);
        answer(reply, true);
      }
      case 5, 6, 8, 11, 22, 29, 34, 42 -> {}  // paused, resumed, app events, options, what is paid for it
      case 7 -> listener = data.readStrongBinder();
      case 9 -> screen.show(null, fullScreen, null);
      case 12 -> {
        reply.writeNoException();
        size.write(reply);
      }
      case 13 -> {
        size = new AdSizes(SafeParcels.readArgument(data));
        if (banner != null) banner.size(size);
      }
      case 20 -> clicks = data.readStrongBinder();
      case 23 -> answer(reply, loading);
      case 26, 32, 33 -> answer(reply, (IBinder) null);
      case 31 -> answer(reply, unit);
      case 40 -> appOpen = data.readStrongBinder();
      case 41 -> answer(reply, response);
      case 43 -> {
        SafeParcels.readArgument(data);
        load(data.readStrongBinder());
      }
      case 44 -> screen.show(unwrap(data.readStrongBinder()) instanceof Activity a ? a : null, fullScreen, null);
      case 45 -> fullScreen = data.readStrongBinder();
      case 46 -> answer(reply, false);
      case 47 -> {
        reply.writeNoException();
        reply.writeLong(placement);
      }
      case 48 -> placement = data.readLong();
      default -> {
        return false;
      }
    }
    return true;
  }

  /** {@code callback} is that of an interstitial, null for the others. */
  private void load(IBinder callback) {
    loading = true;
    main.post(() -> {
      loading = false;
      if (gone) return;
      Ads.Failure failure = Ads.load(callback != null ? "interstitial" : appOpen != null ? "app-open" : "banner");
      if (failure != null) {
        if (callback != null) send(callback, LOADED, 2, p -> Ads.writeError(p, failure.code, failure.message));
        else if (appOpen != null) send(appOpen, APP_OPEN + "IAppOpenAdLoadCallback", 3, p -> Ads.writeError(p, failure.code, failure.message));
        else if (listener != null) send(listener, LISTENER, FAILED, p -> Ads.writeError(p, failure.code, failure.message));
        return;
      }
      response = new AdResponse();
      screen.loaded();
      if (callback != null) {
        send(callback, LOADED, 1, p -> {});
      } else if (appOpen != null) {
        send(appOpen, APP_OPEN + "IAppOpenAdLoadCallback", 1, p -> p.writeStrongBinder(new AppOpen(unit, response)));
      } else {
        if (banner != null) banner.loaded(this::clicked);
        tell(ON_LOADED);
        tell(IMPRESSION);
      }
    });
  }

  private void clicked() {
    if (clicks != null) send(clicks, CLICKS, 1, p -> {});
    tell(CLICKED);
    tell(OPENED);
    tell(CLOSED);
  }

  private void tell(int call) {
    if (listener != null) send(listener, LISTENER, call, p -> {});
  }

  /** An app open ad that has been loaded. */
  private static final class AppOpen extends ModuleBinder {
    private final String unit;
    private final AdResponse response;
    private final AdScreen screen;
    private long placement;

    AppOpen(String unit, AdResponse response) {
      super(APP_OPEN + "IAppOpenAd");
      this.unit = unit;
      this.response = response;
      screen = new AdScreen(unit, AdScreen.APP_OPEN);
      screen.loaded();
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      switch (code) {
        case 4 -> {
          Activity over = unwrap(data.readStrongBinder()) instanceof Activity a ? a : null;
          screen.show(over, data.readStrongBinder(), null);
        }
        case 5 -> answer(reply, response);
        case 6, 7 -> {}  // immersive, what is paid for it
        case 8 -> answer(reply, unit);
        case 9 -> {
          reply.writeNoException();
          reply.writeLong(placement);
        }
        case 10 -> placement = data.readLong();
        default -> {
          return false;
        }
      }
      return true;
    }
  }
}
