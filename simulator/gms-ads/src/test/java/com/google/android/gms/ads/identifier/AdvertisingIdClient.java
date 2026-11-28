package com.google.android.gms.ads.identifier;

public class AdvertisingIdClient {

  public static final class Info {
    private final String id;
    private final boolean limitAdTrackingEnabled;

    public Info(String id, boolean limitAdTrackingEnabled) {
      this.id = id;
      this.limitAdTrackingEnabled = limitAdTrackingEnabled;
    }

    public String getId() {
      return id;
    }

    public boolean isLimitAdTrackingEnabled() {
      return limitAdTrackingEnabled;
    }
  }
}
