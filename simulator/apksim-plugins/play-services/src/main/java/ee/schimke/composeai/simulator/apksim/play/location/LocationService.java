package ee.schimke.composeai.simulator.apksim.play.location;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.readArgument;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeBoolField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;

import android.app.Application;
import android.app.PendingIntent;
import android.content.Intent;
import android.location.Location;
import android.os.Binder;
import android.os.IBinder;
import android.os.Parcel;
import android.os.Parcelable;
import android.os.RemoteException;
import android.provider.Settings;
import ee.schimke.composeai.simulator.apksim.play.gms.GmsBinder;
import ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels;
import java.util.List;

/**
 * {@code IGoogleLocationManagerService}, the service behind {@code FusedLocationProviderClient}, {@code GeofencingClient},
 * {@code ActivityRecognitionClient} and {@code SettingsClient}. Clients of 21.x make the calls with a status callback, which the features listed here say are
 * answered; the ones before them, and 21.x without those features, make the older calls.
 */
final class LocationService extends GmsBinder {
  private static final String DESCRIPTOR = "com.google.android.gms.location.internal.IGoogleLocationManagerService";
  private static final String STATUS_LOCATION = "com.google.android.gms.location.internal.ILocationStatusCallback";
  private static final String STATUS_AVAILABILITY =
      "com.google.android.gms.location.internal.ILocationAvailabilityStatusCallback";
  private static final String STATUS_BOOLEAN = "com.google.android.gms.location.internal.IBooleanStatusCallback";
  private static final String PROVIDER_CALLBACK =
      "com.google.android.gms.location.internal.IFusedLocationProviderCallback";
  private static final String SETTINGS_CALLBACK = "com.google.android.gms.location.internal.ISettingsCallbacks";
  private static final String CANCEL_TOKEN = "com.google.android.gms.common.internal.ICancelToken";

  private static final List<String> FEATURES = List.of("get_current_location", "get_last_location_with_request",
      "location_updates_with_callback", "google_location_accuracy_enabled", "geofences_with_callback");

  private static final String GEOFENCER_CALLBACKS = "com.google.android.gms.location.internal.IGeofencerCallbacks";

  private static final int TX_REMOVE_GEOFENCES_OF_INTENT = 2;
  private static final int TX_REMOVE_GEOFENCES_WITH_IDS = 3;
  private static final int TX_ACTIVITY_UPDATES_EVERY = 5;
  private static final int TX_REMOVE_ACTIVITY_UPDATES = 6;
  private static final int TX_LAST_LOCATION = 7;
  private static final int TX_AVAILABILITY = 34;
  private static final int TX_ADD_GEOFENCES_FOR_IDS = 57;
  private static final int TX_UPDATE_REQUEST = 59;
  private static final int TX_CHECK_SETTINGS = 63;
  private static final int TX_FLUSH = 67;
  private static final int TX_ACTIVITY_UPDATES = 70;
  private static final int TX_ACTIVITY_TRANSITIONS = 72;
  private static final int TX_REMOVE_ACTIVITY_TRANSITIONS = 73;
  private static final int TX_REMOVE_GEOFENCES_FOR_IDS = 74;
  private static final int TX_LAST_LOCATION_FOR_PACKAGE = 80;
  private static final int TX_LAST_LOCATION_WITH_REQUEST = 82;
  private static final int TX_CURRENT_LOCATION = 87;
  private static final int TX_ADD_UPDATES = 88;
  private static final int TX_REMOVE_UPDATES = 89;
  private static final int TX_LAST_LOCATION_TO_RECEIVER = 90;
  private static final int TX_AVAILABILITY_TO_RECEIVER = 91;
  private static final int TX_CURRENT_LOCATION_TO_RECEIVER = 92;
  private static final int TX_ACCURACY_ENABLED = 95;
  private static final int TX_ADD_GEOFENCES = 97;
  private static final int TX_REMOVE_GEOFENCES = 98;

  private static final int OPERATION_ADD = 1;
  private static final int GRANULARITY_COARSE = 1;

  private final Application app;
  private final LocationUpdates updates;

  LocationService(Application app) {
    super(DESCRIPTOR, FEATURES);
    this.app = app;
    this.updates = FusedLocation.UPDATES;
  }

  @Override
  public boolean call(int code, Parcel data, Parcel reply) throws RemoteException {
    switch (code) {
      case TX_LAST_LOCATION, TX_LAST_LOCATION_FOR_PACKAGE -> {
        requirePermission();
        Location l = FusedLocation.forApp(app, FusedLocation.lastLocation(app), false);
        reply.writeNoException();
        writeNullable(reply, l, Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
      }
      case TX_LAST_LOCATION_WITH_REQUEST, TX_LAST_LOCATION_TO_RECEIVER -> {
        SafeParcels.Fields request = readArgument(data);
        long maxAge = request == null ? Long.MAX_VALUE : request.longer(1, Long.MAX_VALUE);
        boolean coarse = request != null && request.integer(2, 0) == GRANULARITY_COARSE;
        IBinder callback = code == TX_LAST_LOCATION_WITH_REQUEST ? data.readStrongBinder() : receiver(data);
        requirePermission();
        Location l = FusedLocation.lastLocation(app);
        if (l != null && FusedLocation.age(l) > maxAge) l = null;
        answer(callback, FusedLocation.forApp(app, l, coarse));
        reply.writeNoException();
      }
      case TX_CURRENT_LOCATION, TX_CURRENT_LOCATION_TO_RECEIVER -> {
        SafeParcels.Fields request = readArgument(data);
        long maxAge = request.longer(1, 60_000);
        long duration = request.longer(4, 30_000);
        boolean coarse = request.integer(2, 0) == GRANULARITY_COARSE;
        IBinder callback = code == TX_CURRENT_LOCATION ? data.readStrongBinder() : receiver(data);
        requirePermission();
        Runnable cancel = updates.current(app, maxAge, duration, coarse, l -> answer(callback, l));
        reply.writeNoException();
        reply.writeStrongBinder(new CancelToken(cancel));
      }
      case TX_ADD_UPDATES -> {
        LocationUpdates.Receiver receiver = updatesReceiver(data);
        LocationUpdates.Request request = LocationUpdates.Request.of(readArgument(data));
        IBinder status = data.readStrongBinder();
        requirePermission();
        updates.add(app, receiver, request, () -> sendStatus(status, STATUS_SUCCESS, null));
        reply.writeNoException();
      }
      case TX_REMOVE_UPDATES -> {
        LocationUpdates.Receiver receiver = updatesReceiver(data);
        IBinder status = data.readStrongBinder();
        updates.remove(receiver, () -> sendStatus(status, STATUS_SUCCESS, null));
        reply.writeNoException();
      }
      case TX_UPDATE_REQUEST -> {  // LocationRequestUpdateData, the older way to add and to remove
        SafeParcels.Fields update = readArgument(data);
        LocationUpdates.Receiver receiver = new LocationUpdates.Receiver(
            update.binder(3), update.binder(5), update.parcelable(4, PendingIntent.CREATOR), null);
        IBinder callback = update.binder(6);
        Runnable done = () -> sendProviderResult(callback);
        if (update.integer(1, OPERATION_ADD) == OPERATION_ADD) {
          SafeParcels.Fields internal = update.object(2);
          LocationUpdates.Request request = LocationUpdates.Request.of(internal.object(1));
          requirePermission();
          updates.add(app, receiver, request, done);
        } else {
          updates.remove(receiver, done);
        }
        reply.writeNoException();
      }
      case TX_AVAILABILITY -> {
        requirePermission();
        reply.writeNoException();
        reply.writeInt(1);
        LocationUpdates.writeAvailability(reply, updates.available(app));
      }
      case TX_AVAILABILITY_TO_RECEIVER -> {
        readArgument(data);
        IBinder callback = receiver(data);
        requirePermission();
        send(callback, STATUS_AVAILABILITY, 1, p -> {
          p.writeInt(1);
          writeStatus(p, STATUS_SUCCESS, null, null);
          p.writeInt(1);
          LocationUpdates.writeAvailability(p, updates.available(app));
        });
        reply.writeNoException();
      }
      case TX_ACCURACY_ENABLED -> {
        send(data.readStrongBinder(), STATUS_BOOLEAN, 1, p -> {
          p.writeInt(1);
          writeStatus(p, STATUS_SUCCESS, null, null);
          p.writeInt(FusedLocation.locationEnabled(app) ? 1 : 0);
        });
        reply.writeNoException();
      }
      case TX_FLUSH -> {  // no fix is held back, so there is none to deliver first
        IBinder callback = data.readStrongBinder();
        requirePermission();
        FusedLocation.onMain(() -> sendProviderResult(callback));
        reply.writeNoException();
      }
      case TX_CHECK_SETTINGS -> {
        readArgument(data);
        sendSettings(data.readStrongBinder());
        reply.writeNoException();
      }
      case TX_ADD_GEOFENCES, TX_ADD_GEOFENCES_FOR_IDS -> {
        SafeParcels.Fields request = readArgument(data);
        PendingIntent intent = pendingIntent(data);
        IBinder callback = data.readStrongBinder();
        String[] ids = request.objects(1).stream().map(f -> f.string(1)).toArray(String[]::new);
        FusedLocation.GEOFENCES.add(app, request, intent, status -> {
          if (code == TX_ADD_GEOFENCES) {
            sendStatus(callback, status, null);
          } else {
            send(callback, GEOFENCER_CALLBACKS, 1, p -> {
              p.writeInt(status);
              p.writeStringArray(ids);
            });
          }
        });
        reply.writeNoException();
      }
      case TX_REMOVE_GEOFENCES -> {
        SafeParcels.Fields request = readArgument(data);
        PendingIntent intent = request.parcelable(2, PendingIntent.CREATOR);
        List<String> ids = intent == null ? request.strings(1) : null;
        IBinder callback = data.readStrongBinder();
        FusedLocation.GEOFENCES.remove(ids, intent, () -> sendStatus(callback, STATUS_SUCCESS, null));
        reply.writeNoException();
      }
      case TX_REMOVE_GEOFENCES_FOR_IDS -> {
        SafeParcels.Fields request = readArgument(data);
        removeGeofences(request.strings(1), request.parcelable(2, PendingIntent.CREATOR), data.readStrongBinder());
        reply.writeNoException();
      }
      case TX_REMOVE_GEOFENCES_WITH_IDS -> {
        List<String> ids = data.createStringArrayList();
        removeGeofences(ids, null, data.readStrongBinder());
        reply.writeNoException();
      }
      case TX_REMOVE_GEOFENCES_OF_INTENT -> {
        PendingIntent intent = pendingIntent(data);
        removeGeofences(null, intent, data.readStrongBinder());
        reply.writeNoException();
      }
      case TX_ACTIVITY_UPDATES, TX_ACTIVITY_UPDATES_EVERY -> {
        long interval;
        if (code == TX_ACTIVITY_UPDATES) {
          interval = readArgument(data).longer(1, 0);
        } else {
          interval = data.readLong();
          data.readInt();  // always true
        }
        PendingIntent intent = pendingIntent(data);
        IBinder callback = code == TX_ACTIVITY_UPDATES ? data.readStrongBinder() : null;
        requireActivityPermission();
        FusedLocation.ACTIVITIES.requestUpdates(app, intent, interval, () -> sendStatus(callback, STATUS_SUCCESS, null));
        reply.writeNoException();
      }
      case TX_REMOVE_ACTIVITY_UPDATES -> {
        FusedLocation.ACTIVITIES.removeUpdates(pendingIntent(data), () -> {});
        reply.writeNoException();
      }
      case TX_ACTIVITY_TRANSITIONS -> {
        SafeParcels.Fields request = readArgument(data);
        PendingIntent intent = pendingIntent(data);
        IBinder callback = data.readStrongBinder();
        requireActivityPermission();
        FusedLocation.ACTIVITIES.requestTransitions(app, intent, request, () -> sendStatus(callback, STATUS_SUCCESS, null));
        reply.writeNoException();
      }
      case TX_REMOVE_ACTIVITY_TRANSITIONS -> {
        PendingIntent intent = pendingIntent(data);
        IBinder callback = data.readStrongBinder();
        FusedLocation.ACTIVITIES.removeTransitions(intent, () -> sendStatus(callback, STATUS_SUCCESS, null));
        reply.writeNoException();
      }
      default -> {
        return false;
      }
    }
    return true;
  }

  /** The callback in a LocationReceiver that waits for one answer. */
  private static IBinder receiver(Parcel data) {
    return readArgument(data).binder(3);
  }

  /** The LocationReceiver of a request for updates: 1 a listener, 2 a callback, 3 a PendingIntent. */
  private static LocationUpdates.Receiver updatesReceiver(Parcel data) {
    SafeParcels.Fields f = readArgument(data);
    int type = f.integer(1, 0);
    IBinder binder = f.binder(3);
    return new LocationUpdates.Receiver(
        type == 1 ? binder : null, type == 2 ? binder : null, f.parcelable(4, PendingIntent.CREATOR), f.binder(2));
  }

  private void requirePermission() {
    if (FusedLocation.hasFinePermission(app) || FusedLocation.hasCoarsePermission(app)) return;
    throw new SecurityException("uid " + app.getApplicationInfo().uid + " does not have any of "
        + "[android.permission.ACCESS_FINE_LOCATION, android.permission.ACCESS_COARSE_LOCATION].");
  }

  /** As older clients ask for it, whose callback is told what was removed. */
  private static void removeGeofences(List<String> ids, PendingIntent intent, IBinder callback) {
    boolean byId = intent == null;
    FusedLocation.GEOFENCES.remove(byId ? ids : null, intent, () -> send(callback, GEOFENCER_CALLBACKS, byId ? 2 : 3, p -> {
      p.writeInt(STATUS_SUCCESS);
      if (byId) p.writeStringArray(ids.toArray(String[]::new));
      else writeNullable(p, intent, 0);
    }));
  }

  /** Asked for since Android 10; before, the permission was Play services' own, given at install. */
  private void requireActivityPermission() {
    if (DetectedActivities.permitted(app)) return;
    throw new SecurityException("Activity detection usage requires the android.permission.ACTIVITY_RECOGNITION permission");
  }

  private static PendingIntent pendingIntent(Parcel data) {
    return data.readInt() == 0 ? null : PendingIntent.CREATOR.createFromParcel(data);
  }

  private static void writeNullable(Parcel p, Parcelable value, int flags) {
    p.writeInt(value == null ? 0 : 1);
    if (value != null) value.writeToParcel(p, flags);
  }

  private static void answer(IBinder callback, Location l) {
    send(callback, STATUS_LOCATION, 1, p -> {
      p.writeInt(1);
      writeStatus(p, STATUS_SUCCESS, null, null);
      writeNullable(p, l, 0);
    });
  }

  private static void sendProviderResult(IBinder callback) {
    if (callback == null) return;
    send(callback, PROVIDER_CALLBACK, 1, p -> {
      p.writeInt(1);
      int result = beginSafeParcel(p);
      writeParcelableField(p, 1, out -> writeStatus(out, STATUS_SUCCESS, null, null));
      finishSafeParcel(p, result);
    });
  }

  /** The settings are as wanted while the device's location is on; else the app is offered the location settings. */
  private void sendSettings(IBinder callback) {
    boolean on = FusedLocation.locationEnabled(app);
    PendingIntent settings = on ? null : PendingIntent.getActivity(
        app, 0, new Intent(Settings.ACTION_LOCATION_SOURCE_SETTINGS), PendingIntent.FLAG_IMMUTABLE);
    send(callback, SETTINGS_CALLBACK, 1, p -> {
      p.writeInt(1);
      int result = beginSafeParcel(p);  // LocationSettingsResult
      writeParcelableField(p, 1, out ->
          writeStatus(out, on ? STATUS_SUCCESS : STATUS_RESOLUTION_REQUIRED, on ? null : "RESOLUTION_REQUIRED", settings));
      writeParcelableField(p, 2, out -> {
        int states = beginSafeParcel(out);
        writeBoolField(out, 1, on);  // GPS and network usable, and Bluetooth
        writeBoolField(out, 2, on);
        writeBoolField(out, 3, true);
        writeBoolField(out, 4, true);  // and present
        writeBoolField(out, 5, true);
        writeBoolField(out, 6, true);
        finishSafeParcel(out, states);
      });
      finishSafeParcel(p, result);
    });
  }

  private static final class CancelToken extends Binder {
    private final Runnable cancel;

    CancelToken(Runnable cancel) {
      this.cancel = cancel;
      attachInterface(null, CANCEL_TOKEN);
    }

    @Override
    protected boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
      if (code != 2) return super.onTransact(code, data, reply, flags);
      data.enforceInterface(CANCEL_TOKEN);
      cancel.run();
      return true;
    }
  }
}
