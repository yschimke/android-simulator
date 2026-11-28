package com.google.android.gms.nearby.connection;

/** Test mirror of {@code com.google.android.gms.nearby.connection.PayloadCallback}. */
public abstract class PayloadCallback {
  public abstract void onPayloadReceived(String endpointId, Payload payload);

  public abstract void onPayloadTransferUpdate(String endpointId, PayloadTransferUpdate update);
}
