package ee.schimke.composeai.simulator.apksim.play.ads;

import android.content.Context;
import android.os.IBinder;
import android.os.Parcel;
import android.widget.FrameLayout;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;

/** Where the ads client begins: each of these makes one kind of thing, for a context, and hands the client its Binder. */
public class AdsCreator extends ModuleBinder {
  static final String CLIENT = "com.google.android.gms.ads.internal.client.";
  protected static final String SETTINGS = CLIENT + "IMobileAdsSettingManagerCreator";
  protected static final String ADS = CLIENT + "IAdManagerCreator";
  protected static final String LOADERS = CLIENT + "IAdLoaderBuilderCreator";
  protected static final String NATIVE_VIEWS = "com.google.android.gms.ads.internal.formats.client.INativeAdViewDelegateCreator";
  protected static final String REWARDED = "com.google.android.gms.ads.internal.rewarded.client.IRewardedAdCreator";

  private final String kind;

  protected AdsCreator(String kind) {
    super(kind);
    this.kind = kind;
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    if (code != (kind.equals(ADS) ? 2 : 1)) return false;
    Context context = (Context) unwrap(data.readStrongBinder());
    IBinder made = switch (kind) {
      case SETTINGS -> AdsSettings.THE;
      case ADS -> {
        AdSizes size = new AdSizes(SafeParcels.readArgument(data));
        String unit = data.readString();
        data.readStrongBinder();  // the app's adapters for other networks
        data.readInt();  // the client's version
        yield new AdManager(context, size, unit, data.readInt());
      }
      case LOADERS -> new AdLoaders(context, data.readString());
      case NATIVE_VIEWS -> new NativeAdFrame((FrameLayout) unwrap(data.readStrongBinder()), (FrameLayout) unwrap(data.readStrongBinder()));
      default -> new RewardedAd(data.readString());
    };
    return answer(reply, made);
  }
}
