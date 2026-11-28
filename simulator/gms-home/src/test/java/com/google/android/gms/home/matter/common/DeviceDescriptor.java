package com.google.android.gms.home.matter.common;

/** Test-only mirror of {@code com.google.android.gms.home.matter.common.DeviceDescriptor}. */
public final class DeviceDescriptor {

  private final int vendorId;
  private final int productId;

  private DeviceDescriptor(int vendorId, int productId) {
    this.vendorId = vendorId;
    this.productId = productId;
  }

  public int getVendorId() {
    return vendorId;
  }

  public int getProductId() {
    return productId;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private int vendorId;
    private int productId;

    public Builder setVendorId(int vendorId) {
      this.vendorId = vendorId;
      return this;
    }

    public Builder setProductId(int productId) {
      this.productId = productId;
      return this;
    }

    public DeviceDescriptor build() {
      return new DeviceDescriptor(vendorId, productId);
    }
  }
}
