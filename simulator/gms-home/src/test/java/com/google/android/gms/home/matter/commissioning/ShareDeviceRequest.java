package com.google.android.gms.home.matter.commissioning;

/**
 * Test-only mirror of {@code com.google.android.gms.home.matter.commissioning.ShareDeviceRequest}.
 */
public final class ShareDeviceRequest {

  private final String deviceName;

  public ShareDeviceRequest(String deviceName) {
    this.deviceName = deviceName;
  }

  public String getDeviceName() {
    return deviceName;
  }
}
