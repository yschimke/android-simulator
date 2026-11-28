package com.google.android.gms.wallet;

/** Test-only mirror of {@code com.google.android.gms.wallet.PaymentData}. */
public final class PaymentData {
  private final String json;

  private PaymentData(String json) {
    this.json = json;
  }

  public static PaymentData fromJson(String json) {
    return new PaymentData(json);
  }

  public String toJson() {
    return json;
  }
}
