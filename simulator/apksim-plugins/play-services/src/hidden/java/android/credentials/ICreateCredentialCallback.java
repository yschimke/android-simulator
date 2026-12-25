package android.credentials;

import android.app.PendingIntent;
import android.os.IInterface;
import android.os.RemoteException;

/** Not in the SDK. */
public interface ICreateCredentialCallback extends IInterface {
  void onPendingIntent(PendingIntent chooser) throws RemoteException;

  void onResponse(CreateCredentialResponse response) throws RemoteException;

  void onError(String type, String message) throws RemoteException;
}
