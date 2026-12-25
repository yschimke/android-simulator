package android.os;

/** Not in the SDK. */
public interface ICancellationSignal extends IInterface {
  void cancel() throws RemoteException;

  abstract class Stub extends Binder implements ICancellationSignal {
    @Override
    public IBinder asBinder() {
      return this;
    }
  }
}
