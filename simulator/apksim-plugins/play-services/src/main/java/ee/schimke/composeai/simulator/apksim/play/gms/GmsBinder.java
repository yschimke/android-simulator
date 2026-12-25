package ee.schimke.composeai.simulator.apksim.play.gms;

import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.beginSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.finishSafeParcel;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeIntField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeListField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeLongField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeParcelableField;
import static ee.schimke.composeai.simulator.apksim.play.gms.SafeParcels.writeStringField;

import android.app.PendingIntent;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import java.util.List;
import java.util.function.Consumer;

/**
 * A Play services API as its client library binds it: the broker, which hands the client the service, and the service
 * itself, one Binder here. {@code features} are the names in the client's own list of features that the service
 * answers, each with a space and the version when the client asks for one above 2: it takes an older call, or none, for
 * one that is not listed.
 */
public abstract class GmsBinder extends Binder {
  private static final String BROKER = "com.google.android.gms.common.internal.IGmsServiceBroker";
  private static final String CALLBACKS = "com.google.android.gms.common.internal.IGmsCallbacks";
  public static final String STATUS_CALLBACK = "com.google.android.gms.common.api.internal.IStatusCallback";

  private static final int TX_GET_SERVICE = 46;
  private static final int CB_CONNECTED = 1;
  private static final int CB_CONNECTED_WITH_INFO = 3;

  public static final int STATUS_SUCCESS = 0;
  public static final int STATUS_RESOLUTION_REQUIRED = 6;

  private final String descriptor;
  private final List<String> features;

  public GmsBinder(String descriptor, List<String> features) {
    this.descriptor = descriptor;
    this.features = features;
    attachInterface(null, descriptor);
  }

  /** A call of the service's own interface, its token read. False for one that is not answered. */
  public abstract boolean call(int code, Parcel data, Parcel reply) throws RemoteException;

  /** Whether a client connects to this one. Otherwise {@link #TX_GET_SERVICE} is a call like any other of the interface. */
  public boolean isService() {
    return true;
  }

  /** The service for the client whose {@code request} this is (GetServiceRequest): a new one when each client has its own. */
  public GmsBinder service(Parcel request) {
    return this;
  }

  @Override
  protected final boolean onTransact(int code, Parcel data, Parcel reply, int flags) throws RemoteException {
    if (code == INTERFACE_TRANSACTION) {
      reply.writeString(descriptor);
      return true;
    }
    if (code == TX_GET_SERVICE && isService()) {
      data.enforceInterface(BROKER);
      IBinder callbacks = data.readStrongBinder();
      service(data).connected(callbacks);
      if (reply != null) reply.writeNoException();
      return true;
    }
    data.enforceInterface(descriptor);
    if (call(code, data, reply)) return true;
    System.err.println("[apksim] Play services: no answer to call " + code + " of " + descriptor);
    return super.onTransact(code, data, reply, flags);
  }

  private void connected(IBinder callbacks) throws RemoteException {
    if (callbacks == null) return;
    boolean taken = false;
    if (!features.isEmpty()) {
      taken = send(callbacks, CALLBACKS, CB_CONNECTED_WITH_INFO, p -> {
        p.writeInt(STATUS_SUCCESS);
        p.writeStrongBinder(this);
        p.writeInt(1);
        int info = beginSafeParcel(p);  // ConnectionInfo
        writeListField(p, 2, features, (out, name) -> {
          int feature = beginSafeParcel(out);
          String[] versioned = name.split(" ");
          int version = versioned.length > 1 ? Integer.parseInt(versioned[1]) : 2;
          writeStringField(out, 1, versioned[0]);
          writeIntField(out, 2, version);  // as an int and a long
          writeLongField(out, 3, version);
          finishSafeParcel(out, feature);
        });
        finishSafeParcel(p, info);
      });
    }
    if (taken) return;
    send(callbacks, CALLBACKS, CB_CONNECTED, p -> {
      p.writeInt(STATUS_SUCCESS);
      p.writeStrongBinder(this);
      p.writeInt(1);
      new Bundle().writeToParcel(p, 0);
    });
  }

  /** Calls a callback of the client's. False when it has no such call, or is gone. */
  public static boolean send(IBinder callback, String descriptor, int code, Consumer<Parcel> arguments) {
    Parcel data = Parcel.obtain();
    Parcel reply = Parcel.obtain();
    try {
      data.writeInterfaceToken(descriptor);
      arguments.accept(data);
      return callback.transact(code, data, reply, 0);
    } catch (RemoteException gone) {
      return false;
    } finally {
      data.recycle();
      reply.recycle();
    }
  }

  /** A Status, without the null marker an argument has before it. */
  public static void writeStatus(Parcel p, int code, String message, PendingIntent resolution) {
    int status = beginSafeParcel(p);
    writeIntField(p, 1, code);
    writeStringField(p, 2, message);
    if (resolution != null) writeParcelableField(p, 3, out -> resolution.writeToParcel(out, 0));
    finishSafeParcel(p, status);
  }

  /** The answer of the calls that have nothing else to say. */
  public static void sendStatus(IBinder callback, int code, String message) {
    if (callback == null) return;
    send(callback, STATUS_CALLBACK, 1, p -> {
      p.writeInt(1);
      writeStatus(p, code, message, null);
    });
  }
}
