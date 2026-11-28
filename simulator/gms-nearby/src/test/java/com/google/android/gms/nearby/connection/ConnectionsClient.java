package com.google.android.gms.nearby.connection;

import com.google.android.gms.tasks.Task;
import java.util.List;

/** Test mirror of {@code com.google.android.gms.nearby.connection.ConnectionsClient}. */
public interface ConnectionsClient {
  Task<Void> startAdvertising(
      String name,
      String serviceId,
      ConnectionLifecycleCallback connectionLifecycleCallback,
      AdvertisingOptions options);

  Task<Void> startAdvertising(
      byte[] endpointInfo,
      String serviceId,
      ConnectionLifecycleCallback connectionLifecycleCallback,
      AdvertisingOptions options);

  void stopAdvertising();

  Task<Void> startDiscovery(
      String serviceId,
      EndpointDiscoveryCallback endpointDiscoveryCallback,
      DiscoveryOptions options);

  void stopDiscovery();

  Task<Void> requestConnection(
      String name, String endpointId, ConnectionLifecycleCallback connectionLifecycleCallback);

  Task<Void> acceptConnection(String endpointId, PayloadCallback payloadCallback);

  Task<Void> rejectConnection(String endpointId);

  void disconnectFromEndpoint(String endpointId);

  void stopAllEndpoints();

  Task<Void> sendPayload(String endpointId, Payload payload);

  Task<Void> sendPayload(List<String> endpointIds, Payload payload);

  Task<Void> cancelPayload(long payloadId);
}
