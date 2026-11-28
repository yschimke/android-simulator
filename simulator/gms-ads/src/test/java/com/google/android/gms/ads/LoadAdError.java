package com.google.android.gms.ads;

public final class LoadAdError extends AdError {
  private final ResponseInfo responseInfo;

  public LoadAdError(
      int code, String message, String domain, AdError cause, ResponseInfo responseInfo) {
    super(code, message, domain, cause);
    this.responseInfo = responseInfo;
  }

  public ResponseInfo getResponseInfo() {
    return responseInfo;
  }
}
