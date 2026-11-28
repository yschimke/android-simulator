package com.google.android.gms.nearby.connection;

/** Test mirror of {@code com.google.android.gms.nearby.connection.EndpointDiscoveryCallback}. */
public abstract class EndpointDiscoveryCallback {
  public abstract void onEndpointFound(String endpointId, DiscoveredEndpointInfo info);

  public abstract void onEndpointLost(String endpointId);
}
