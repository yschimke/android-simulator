package com.google.android.datatransport.runtime.backends;

/** Test-only stand-in for the server's answer. */
public class BackendResponse {
  public final long waitMillis;

  private BackendResponse(long waitMillis) {
    this.waitMillis = waitMillis;
  }

  public static BackendResponse ok(long nextRequestWaitMillis) {
    return new BackendResponse(nextRequestWaitMillis);
  }
}
