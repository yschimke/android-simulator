package com.google.android.gms.common;

public final class GooglePlayServicesNotAvailableException extends Exception {
  public final int errorCode;

  public GooglePlayServicesNotAvailableException(int errorCode) {
    super("Google Play services not available: " + errorCode);
    this.errorCode = errorCode;
  }
}
