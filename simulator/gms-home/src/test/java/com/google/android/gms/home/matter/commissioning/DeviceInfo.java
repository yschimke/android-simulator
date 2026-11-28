package com.google.android.gms.home.matter.commissioning;

/** Test-only mirror of {@code com.google.android.gms.home.matter.commissioning.DeviceInfo}. */
public final class DeviceInfo {

  private final int vendorId;
  private final int productId;

  public DeviceInfo(int vendorId, int productId) {
    this.vendorId = vendorId;
    this.productId = productId;
  }

  public int getVendorId() {
    return vendorId;
  }

  public int getProductId() {
    return productId;
  }
}
