package com.google.android.datatransport.runtime;

/** Test-only stand-in for one telemetry event. */
public class EventInternal {
  public String getTransportName() {
    return "FIREBASE_CRASHLYTICS_REPORT";
  }

  public byte[] getPayload() {
    return new byte[] {1};
  }
}
