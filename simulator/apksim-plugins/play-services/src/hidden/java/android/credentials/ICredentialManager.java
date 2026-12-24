package android.credentials;

import android.os.IBinder;
import android.os.ICancellationSignal;
import android.os.IInterface;
import android.os.RemoteException;

/** Not in the SDK: what CredentialService answers of it. The framework's own is there when it runs. */
public interface ICredentialManager extends IInterface {
  String DESCRIPTOR = "android.credentials.ICredentialManager";

  class Default implements ICredentialManager {
    public ICancellationSignal executeGetCredential(
        GetCredentialRequest request, IGetCredentialCallback callback, String pkg)
        throws RemoteException {
      return null;
    }

    public ICancellationSignal executePrepareGetCredential(
        GetCredentialRequest request,
        IPrepareGetCredentialCallback prepared,
        IGetCredentialCallback callback,
        String pkg)
        throws RemoteException {
      return null;
    }

    public ICancellationSignal executeCreateCredential(
        CreateCredentialRequest request, ICreateCredentialCallback callback, String pkg)
        throws RemoteException {
      return null;
    }

    public ICancellationSignal clearCredentialState(
        ClearCredentialStateRequest request, IClearCredentialStateCallback callback, String pkg)
        throws RemoteException {
      return null;
    }

    public boolean isServiceEnabled() throws RemoteException {
      return false;
    }

    @Override
    public IBinder asBinder() {
      return null;
    }
  }
}
