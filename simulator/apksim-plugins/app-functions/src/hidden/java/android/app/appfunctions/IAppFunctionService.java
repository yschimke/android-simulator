package android.app.appfunctions;

import android.content.pm.SigningInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.RemoteException;

/** Not in the SDK. */
public interface IAppFunctionService extends IInterface {
  void executeAppFunction(
      ExecuteAppFunctionRequest request,
      String caller,
      SigningInfo signing,
      ICancellationCallback cancellation,
      IExecuteAppFunctionCallback callback)
      throws RemoteException;

  abstract class Stub extends Binder implements IAppFunctionService {
    public static IAppFunctionService asInterface(IBinder binder) {
      throw new UnsupportedOperationException();
    }

    @Override
    public IBinder asBinder() {
      return this;
    }
  }
}
