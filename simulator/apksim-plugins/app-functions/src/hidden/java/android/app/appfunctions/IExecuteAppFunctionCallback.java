package android.app.appfunctions;

import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Not in the SDK. */
public interface IExecuteAppFunctionCallback extends IInterface {
  void onSuccess(ExecuteAppFunctionResponse response) throws RemoteException;

  void onError(AppFunctionException error) throws RemoteException;

  abstract class Stub extends Binder implements IExecuteAppFunctionCallback {
    @Override
    public IBinder asBinder() {
      return this;
    }
  }
}
