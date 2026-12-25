package android.credentials;

import android.os.IInterface;
import android.os.RemoteException;

/** Not in the SDK. */
public interface IClearCredentialStateCallback extends IInterface {
  void onSuccess() throws RemoteException;

  void onError(String type, String message) throws RemoteException;
}
