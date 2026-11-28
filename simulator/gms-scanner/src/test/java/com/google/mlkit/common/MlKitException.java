package com.google.mlkit.common;

/** Test-only mirror of {@code com.google.mlkit.common.MlKitException}. */
public class MlKitException extends Exception {
  private final int errorCode;

  public MlKitException(String message, int errorCode) {
    super(message);
    this.errorCode = errorCode;
  }

  public int getErrorCode() {
    return errorCode;
  }
}
