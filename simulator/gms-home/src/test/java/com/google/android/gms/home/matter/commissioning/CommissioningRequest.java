package com.google.android.gms.home.matter.commissioning;

/**
 * Test-only mirror of {@code com.google.android.gms.home.matter.commissioning.CommissioningRequest}.
 */
public final class CommissioningRequest {

  private final String deviceNameHint;
  private final DeviceInfo deviceInfo;

  public CommissioningRequest(String deviceNameHint, DeviceInfo deviceInfo) {
    this.deviceNameHint = deviceNameHint;
    this.deviceInfo = deviceInfo;
  }

  public String getDeviceNameHint() {
    return deviceNameHint;
  }

  public DeviceInfo getDeviceInfo() {
    return deviceInfo;
  }
}
