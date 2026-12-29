package android.app.appfunctions;

import android.os.Binder;
import android.os.IBinder;
import android.os.ICancellationSignal;
import android.os.IInterface;
import android.os.RemoteException;

/** Not in the SDK. */
public interface ICancellationCallback extends IInterface {
  void sendCancellationTransport(ICancellationSignal signal) throws RemoteException;

  abstract class Stub extends Binder implements ICancellationCallback {
    @Override
    public IBinder asBinder() {
      return this;
    }
  }
}
