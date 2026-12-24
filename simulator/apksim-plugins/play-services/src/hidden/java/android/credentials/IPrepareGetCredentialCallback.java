package android.credentials;

import android.os.IInterface;
import android.os.RemoteException;

/** Not in the SDK. */
public interface IPrepareGetCredentialCallback extends IInterface {
  void onResponse(PrepareGetCredentialResponseInternal response) throws RemoteException;

  void onError(String type, String message) throws RemoteException;
}
