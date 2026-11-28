package com.android.installreferrer.api;

import android.content.Context;
import android.os.RemoteException;

/** Compile-only stub mirroring {@code com.android.installreferrer:installreferrer}. */
public abstract class InstallReferrerClient {

  public @interface InstallReferrerResponse {
    int SERVICE_DISCONNECTED = -1;
    int OK = 0;
    int FEATURE_NOT_SUPPORTED = 1;
    int SERVICE_UNAVAILABLE = 2;
    int DEVELOPER_ERROR = 3;
    int PERMISSION_ERROR = 4;
  }

  public static Builder newBuilder(Context context) {
    throw new UnsupportedOperationException("Stub!");
  }

  public abstract boolean isReady();

  public abstract void startConnection(InstallReferrerStateListener listener);

  public abstract void endConnection();

  public abstract ReferrerDetails getInstallReferrer() throws RemoteException;

  public static final class Builder {
    public InstallReferrerClient build() {
      throw new UnsupportedOperationException("Stub!");
    }
  }
}
