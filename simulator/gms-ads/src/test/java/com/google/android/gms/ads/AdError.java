package com.google.android.gms.ads;

public class AdError {
  private final int code;
  private final String message;
  private final String domain;
  private final AdError cause;

  public AdError(int code, String message, String domain, AdError cause) {
    this.code = code;
    this.message = message;
    this.domain = domain;
    this.cause = cause;
  }

  public int getCode() {
    return code;
  }

  public String getMessage() {
    return message;
  }

  public String getDomain() {
    return domain;
  }

  public AdError getCause() {
    return cause;
  }
}
