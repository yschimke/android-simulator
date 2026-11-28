package com.google.android.gms.nearby.connection;

/** Test mirror of {@code com.google.android.gms.nearby.connection.ConnectionInfo}. */
public final class ConnectionInfo {
  private final String endpointName;
  private final String authenticationDigits;
  private final byte[] rawAuthenticationToken;
  private final boolean incomingConnection;

  public ConnectionInfo(
      String endpointName,
      String authenticationDigits,
      byte[] rawAuthenticationToken,
      boolean incomingConnection) {
    this.endpointName = endpointName;
    this.authenticationDigits = authenticationDigits;
    this.rawAuthenticationToken = rawAuthenticationToken;
    this.incomingConnection = incomingConnection;
  }

  public String getEndpointName() {
    return endpointName;
  }

  public String getAuthenticationDigits() {
    return authenticationDigits;
  }

  public byte[] getRawAuthenticationToken() {
    return rawAuthenticationToken;
  }

  public boolean isIncomingConnection() {
    return incomingConnection;
  }
}
