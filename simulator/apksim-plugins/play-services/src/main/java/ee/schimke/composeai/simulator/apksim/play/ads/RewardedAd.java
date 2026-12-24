package ee.schimke.composeai.simulator.apksim.play.ads;

import android.app.Activity;
import android.os.Handler;
import android.os.IBinder;
import android.os.Looper;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;

/** A rewarded or a rewarded interstitial ad (IRewardedAd), whose reward is that of Google's own test ad. */
final class RewardedAd extends ModuleBinder {
  private static final String CLIENT = "com.google.android.gms.ads.internal.rewarded.client.";

  private final String unit;
  private final AdScreen screen;
  private final Reward reward = new Reward();
  private AdResponse response;
  private IBinder callback;
  private long placement;

  RewardedAd(String unit) {
    super(CLIENT + "IRewardedAd");
    this.unit = unit;
    screen = new AdScreen(unit, AdScreen.REWARDED);
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1, 14 -> {
        SafeParcels.readArgument(data);
        load(data.readStrongBinder(), code == 1 ? "rewarded" : "rewarded-interstitial");
      }
      case 2 -> callback = data.readStrongBinder();
      case 3 -> answer(reply, response != null);
      case 5, 10 -> screen.show(unwrap(data.readStrongBinder()) instanceof Activity a ? a : null, callback, reward);
      case 7, 8, 13, 15 -> {}  // server-side verification, metadata, what is paid for it, immersive
      case 9 -> AdResponse.answerBundle(reply);
      case 11 -> answer(reply, reward);
      case 12 -> answer(reply, response);
      case 16 -> answer(reply, unit);
      case 17 -> {
        reply.writeNoException();
        reply.writeLong(placement);
      }
      case 18 -> placement = data.readLong();
      default -> {
        return false;
      }
    }
    return true;
  }

  private void load(IBinder told, String kind) {
    new Handler(Looper.getMainLooper()).post(() -> {
      Ads.Failure failure = Ads.load(kind);
      if (failure == null) {
        response = new AdResponse();
        screen.loaded();
        send(told, CLIENT + "IRewardedAdLoadCallback", 1, p -> {});
      } else {
        send(told, CLIENT + "IRewardedAdLoadCallback", 3, p -> Ads.writeError(p, failure.code, failure.message));
      }
    });
  }

  private static final class Reward extends ModuleBinder {
    Reward() {
      super(CLIENT + "IRewardItem");
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      return switch (code) {
        case 1 -> answer(reply, "coins");
        case 2 -> answer(reply, 10);
        default -> false;
      };
    }
  }
}
