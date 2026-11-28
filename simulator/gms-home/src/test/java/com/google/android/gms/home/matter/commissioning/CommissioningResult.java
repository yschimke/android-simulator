package com.google.android.gms.home.matter.commissioning;

import com.google.android.gms.home.matter.common.DeviceDescriptor;

/**
 * Test-only mirror of {@code com.google.android.gms.home.matter.commissioning.CommissioningResult}.
 */
public final class CommissioningResult {

  private final DeviceDescriptor commissionedDeviceDescriptor;
  private final String deviceName;
  private final String roomName;
  private final String token;

  private CommissioningResult(
      DeviceDescriptor commissionedDeviceDescriptor,
      String deviceName,
      String roomName,
      String token) {
    this.commissionedDeviceDescriptor = commissionedDeviceDescriptor;
    this.deviceName = deviceName;
    this.roomName = roomName;
    this.token = token;
  }

  public DeviceDescriptor getCommissionedDeviceDescriptor() {
    return commissionedDeviceDescriptor;
  }

  public String getDeviceName() {
    return deviceName;
  }

  public String getRoomName() {
    return roomName;
  }

  public String getToken() {
    return token;
  }

  public static Builder builder() {
    return new Builder();
  }

  public static final class Builder {
    private DeviceDescriptor descriptor;
    private String deviceName;
    private String roomName;
    private String token;

    public Builder setCommissionedDeviceDescriptor(DeviceDescriptor descriptor) {
      this.descriptor = descriptor;
      return this;
    }

    public Builder setDeviceName(String deviceName) {
      this.deviceName = deviceName;
      return this;
    }

    public Builder setRoomName(String roomName) {
      this.roomName = roomName;
      return this;
    }

    public Builder setToken(String token) {
      this.token = token;
      return this;
    }

    public CommissioningResult build() {
      return new CommissioningResult(descriptor, deviceName, roomName, token);
    }
  }
}
