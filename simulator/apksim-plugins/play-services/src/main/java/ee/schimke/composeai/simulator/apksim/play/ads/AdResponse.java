package ee.schimke.composeai.simulator.apksim.play.ads;

import android.os.Bundle;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import java.util.UUID;

/** What the app may ask about the answer to its request (IResponseInfo): an id of its own, and Google's own adapter. */
final class AdResponse extends ModuleBinder {
  private final String id = UUID.randomUUID().toString();

  AdResponse() {
    super(AdsCreator.CLIENT + "IResponseInfo");
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    switch (code) {
      case 1 -> answer(reply, "com.google.ads.mediation.admob.AdMobAdapter");
      case 2 -> answer(reply, id);
      case 3 -> answer(reply, 0);  // a list of the networks that were asked
      case 4, 6 -> {}
      case 5 -> answerBundle(reply);
      default -> {
        return false;
      }
    }
    return true;
  }

  static void answerBundle(Parcel reply) {
    reply.writeNoException();
    reply.writeInt(1);
    new Bundle().writeToParcel(reply, 0);
  }
}
