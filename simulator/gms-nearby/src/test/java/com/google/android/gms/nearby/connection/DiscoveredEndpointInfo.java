package com.google.android.gms.nearby.connection;

import java.nio.charset.StandardCharsets;

/** Test mirror of {@code com.google.android.gms.nearby.connection.DiscoveredEndpointInfo}. */
public final class DiscoveredEndpointInfo {
  private final String serviceId;
  private final String endpointName;
  private final byte[] endpointInfo;

  public DiscoveredEndpointInfo(String serviceId, String endpointName) {
    this.serviceId = serviceId;
    this.endpointName = endpointName;
    this.endpointInfo = endpointName.getBytes(StandardCharsets.UTF_8);
  }

  public String getServiceId() {
    return serviceId;
  }

  public String getEndpointName() {
    return endpointName;
  }

  public byte[] getEndpointInfo() {
    return endpointInfo;
  }
}
