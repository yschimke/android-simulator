package ee.schimke.composeai.simulator.apksim.play.home;

import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import ee.schimke.composeai.simulator.apksim.play.gms.ModuleBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.Set;

/**
 * Play services' module that knows Google's signatures (IGoogleCertificatesApi). The client asks it whether the caller
 * of the app's CommissioningService is Play services, and takes nobody for it without the module.
 */
public class GoogleCertificates extends ModuleBinder {
  static final String MODULE = "com.google.android.gms.googlecertificates";
  private static final Set<String> GOOGLES = Set.of(GmsPackages.GMS, GmsPackages.PLAY_STORE);

  protected GoogleCertificates() {
    super("com.google.android.gms.common.internal.IGoogleCertificatesApi");
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) {
    return switch (code) {
      case 5 -> answer(reply, GOOGLES.contains(SafeParcels.readArgument(data).string(1)));  // isGoogleReleaseSigned
      case 7, 9 -> answer(reply, false);  // the newer questions are not answered, so the client asks the one above
      default -> false;
    };
  }
}
