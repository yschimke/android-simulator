package com.google.android.gms.nearby.connection;

/** Test mirror of {@code com.google.android.gms.nearby.connection.ConnectionLifecycleCallback}. */
public abstract class ConnectionLifecycleCallback {
  public abstract void onConnectionInitiated(String endpointId, ConnectionInfo connectionInfo);

  public abstract void onConnectionResult(String endpointId, ConnectionResolution result);

  public abstract void onDisconnected(String endpointId);
}
