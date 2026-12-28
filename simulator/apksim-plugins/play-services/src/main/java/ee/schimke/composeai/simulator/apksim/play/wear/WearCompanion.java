package ee.schimke.composeai.simulator.apksim.play.wear;

import android.content.ComponentName;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import dev.apksim.plugin.PluginContext;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import java.util.List;
import java.util.function.Supplier;

/**
 * The two services of a watch's Wear OS app that {@code androidx.wear:wear-phone-interactions} binds.
 * {@code BridgingManager} throws, and so ends the app, when it cannot. As the watch has no phone here, no notifications
 * are bridged, and {@code RemoteAuthClient} hears that there is no phone to sign in on.
 */
public final class WearCompanion {
  private static final String PACKAGE = "com.google.android.wearable.app";
  private static final String BRIDGING = "android.support.wearable.notifications.";
  private static final String AUTH = "android.support.wearable.authentication.";
  /** {@code RemoteAuthClient.ERROR_PHONE_UNAVAILABLE}. */
  private static final int PHONE_UNAVAILABLE = 1;

  private WearCompanion() {}

  public static void install(PluginContext context) {
    if (!context.application().getPackageManager().hasSystemFeature(PackageManager.FEATURE_WATCH)) return;
    service(context, "BridgingManagerService", BRIDGING + "action.BIND_BRIDGING_MANAGER", Bridging::new);
    service(context, "AuthenticationService", AUTH + "action.OAUTH", Auth::new);
  }

  private static void service(PluginContext context, String name, String action, Supplier<IBinder> binder) {
    context.addBoundService(
        new ComponentName(PACKAGE, PACKAGE + "." + name),
        i -> i != null && action.equals(i.getAction()) && PACKAGE.equals(i.getPackage()),
        i -> binder.get());
  }

  /** Both interfaces have one call of their own, and then this one. */
  private abstract static class Service extends GmsBinder {
    private static final int GET_API_VERSION = 2;

    Service(String descriptor) {
      super(descriptor, List.of());
    }

    @Override
    public boolean isService() {
      return false;
    }

    abstract void run(Parcel data);

    @Override
    public final boolean call(int code, Parcel data, Parcel reply) {
      if (code == 1) run(data);
      else if (code != GET_API_VERSION) return false;
      if (reply != null) {
        reply.writeNoException();
        if (code == GET_API_VERSION) reply.writeInt(1);
      }
      return true;
    }
  }

  private static final class Bridging extends Service {
    Bridging() {
      super(BRIDGING + "IBridgingManagerService");
    }

    @Override
    void run(Parcel data) {}
  }

  private static final class Auth extends Service {
    Auth() {
      super(AUTH + "IAuthenticationRequestService");
    }

    @Override
    void run(Parcel data) {
      if (data.readInt() != 0) Bundle.CREATOR.createFromParcel(data);
      IBinder callback = data.readStrongBinder();
      if (callback == null) return;
      Bundle result = new Bundle();
      result.putInt("errorCode", PHONE_UNAVAILABLE);
      send(callback, AUTH + "IAuthenticationRequestCallback", 1, p -> {
        p.writeInt(1);
        result.writeToParcel(p, 0);
      });
    }
  }
}
