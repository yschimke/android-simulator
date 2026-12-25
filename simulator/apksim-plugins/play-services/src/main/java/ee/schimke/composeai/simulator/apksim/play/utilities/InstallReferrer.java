package ee.schimke.composeai.simulator.apksim.play.utilities;

import android.app.Application;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import java.util.List;

/**
 * Which link led to the app's page in the Play Store: {@code -Dapksim.play.referrer}, for an app that asks at its first
 * launch, or the {@code referrer} command. By itself what the store says of an app that was searched for.
 */
final class InstallReferrer {
  private static final String ORGANIC = "utm_source=google-play&utm_medium=organic";

  private final Application app;
  private volatile String referrer = System.getProperty("apksim.play.referrer", ORGANIC);

  InstallReferrer(Application app) {
    this.app = app;
  }

  static final class Service extends GmsBinder {
    Service() {
      super("com.google.android.finsky.externalreferrer.IGetInstallReferrerService", List.of());
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      if (code != 1) return false;
      Bundle out = Utilities.referrer().details();
      reply.writeNoException();
      reply.writeInt(1);
      out.writeToParcel(reply, 0);
      return true;
    }
  }

  private Bundle details() {
    long installed = 0;
    String version = null;
    try {
      var info = app.getPackageManager().getPackageInfo(app.getPackageName(), 0);
      installed = info.firstInstallTime / 1000;
      version = info.versionName;
    } catch (PackageManager.NameNotFoundException e) {
      // not said
    }
    boolean clicked = !referrer.equals(ORGANIC);
    Bundle out = new Bundle();
    out.putString("install_referrer", referrer);
    out.putLong("referrer_click_timestamp_seconds", clicked ? installed - 60 : 0);
    out.putLong("referrer_click_timestamp_server_seconds", clicked ? installed - 60 : 0);
    out.putLong("install_begin_timestamp_seconds", installed);
    out.putLong("install_begin_timestamp_server_seconds", installed);
    out.putString("install_version", version);
    out.putBoolean("google_play_instant", false);
    return out;
  }

  /** The {@code referrer} command. */
  String command(String[] a) {
    if (a.length == 1) return referrer;
    if (a.length != 2) return "usage: referrer | referrer utm_source=NAME&utm_campaign=NAME";
    referrer = a[1];
    return "ok";
  }
}
