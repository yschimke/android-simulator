package ee.schimke.composeai.simulator.apksim.play.utilities;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.Application;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.os.IBinder;
import android.os.Parcel;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsPackages;
import java.util.Arrays;
import java.util.List;
import java.util.UUID;

/** The advertising id, which the user can reset or delete, and the app set id. Both are made up, and kept with the app's data. */
final class DeviceIds {
  private static final String PERMISSION = "com.google.android.gms.permission.AD_ID";
  private static final String NONE = "00000000-0000-0000-0000-000000000000";
  private static final String USAGE = "usage: adid | adid reset | adid delete | adid UUID";

  private final Application app;

  DeviceIds(Application app) {
    this.app = app;
  }

  private synchronized String kept(String name) {
    SharedPreferences store = app.getSharedPreferences("apksim.google.ids", 0);
    String id = store.getString(name, null);
    if (id == null) store.edit().putString(name, id = UUID.randomUUID().toString()).apply();
    return id;
  }

  private void keep(String id) {
    app.getSharedPreferences("apksim.google.ids", 0).edit().putString("advertising", id).apply();
  }

  /** Zeros once it is deleted, and for an app for Android 13 that does not declare the permission. */
  private String advertising() {
    return app.getApplicationInfo().targetSdkVersion >= 33 && !declared() ? NONE : kept("advertising");
  }

  private boolean declared() {
    try {
      PackageInfo p = app.getPackageManager().getPackageInfo(app.getPackageName(), PackageManager.GET_PERMISSIONS);
      return p.requestedPermissions != null && Arrays.asList(p.requestedPermissions).contains(PERMISSION);
    } catch (PackageManager.NameNotFoundException e) {
      return false;
    }
  }

  /** The same for all apps of a developer when they come from the Play Store, else the app's own. */
  private int appSetScope() {
    try {
      boolean play = GmsPackages.PLAY_STORE.equals(
          app.getPackageManager().getInstallSourceInfo(app.getPackageName()).getInstallingPackageName());
      return play ? 2 : 1;
    } catch (PackageManager.NameNotFoundException | NoSuchMethodError e) {
      return 1;
    }
  }

  /** What {@code AdvertisingIdClient} binds, without a broker. */
  static final class Advertising extends GmsBinder {
    Advertising() {
      super("com.google.android.gms.ads.identifier.internal.IAdvertisingIdService", List.of());
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      String id = Utilities.ids().advertising();
      switch (code) {
        case 1 -> {
          reply.writeNoException();
          reply.writeString(id);
        }
        case 2 -> {  // whether the user wants no ads chosen for them: since 2021 that is a deleted id
          reply.writeNoException();
          reply.writeInt(id.equals(NONE) ? 1 : 0);
        }
        case 6 -> {  // whether it is one set for debugging
          reply.writeNoException();
          reply.writeInt(0);
        }
        default -> {
          return false;
        }
      }
      return true;
    }
  }

  static final class AppSet extends GmsBinder {
    AppSet() {
      super("com.google.android.gms.appset.internal.IAppSetService", List.of("app_set_id"));
    }

    @Override
    public boolean call(int code, Parcel data, Parcel reply) {
      if (code != 1) return false;
      readArgument(data);
      IBinder callback = data.readStrongBinder();
      DeviceIds ids = Utilities.ids();
      send(callback, "com.google.android.gms.appset.internal.IAppSetIdCallback", 1, p -> {
        p.writeInt(1);
        writeStatus(p, STATUS_SUCCESS, null, null);
        p.writeInt(1);
        int info = beginSafeParcel(p);
        writeStringField(p, 1, ids.kept("appSet"));
        writeIntField(p, 2, ids.appSetScope());
        finishSafeParcel(p, info);
      });
      return true;
    }
  }

  /** The {@code adid} command. */
  String command(String[] a) {
    if (a.length == 1) {
      String id = advertising();
      return "advertising=" + id + " limited=" + id.equals(NONE) + " declared=" + declared() + " appset=" + kept("appSet");
    }
    if (a.length > 2) return USAGE;
    switch (a[1]) {
      case "reset" -> keep(UUID.randomUUID().toString());
      case "delete" -> keep(NONE);
      default -> {
        try {
          keep(UUID.fromString(a[1]).toString());
        } catch (IllegalArgumentException e) {
          return USAGE;
        }
      }
    }
    return "ok";
  }
}
