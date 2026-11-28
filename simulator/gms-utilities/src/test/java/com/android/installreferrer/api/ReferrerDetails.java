package com.android.installreferrer.api;

import android.os.Bundle;

public class ReferrerDetails {
  private final Bundle originalBundle;
  private final String referrer;
  private final long clickTimestampSeconds;
  private final long installBeginTimestampSeconds;
  private final boolean googlePlayInstantParam;

  public ReferrerDetails(Bundle originalBundle) {
    this.originalBundle = originalBundle;
    this.referrer = null;
    this.clickTimestampSeconds = 0L;
    this.installBeginTimestampSeconds = 0L;
    this.googlePlayInstantParam = false;
  }

  public ReferrerDetails(
      String referrer,
      long clickTimestampSeconds,
      long installBeginTimestampSeconds,
      boolean googlePlayInstantParam) {
    this.originalBundle = null;
    this.referrer = referrer;
    this.clickTimestampSeconds = clickTimestampSeconds;
    this.installBeginTimestampSeconds = installBeginTimestampSeconds;
    this.googlePlayInstantParam = googlePlayInstantParam;
  }

  public String getInstallReferrer() {
    return originalBundle != null ? originalBundle.getString("install_referrer") : referrer;
  }

  public long getReferrerClickTimestampSeconds() {
    return originalBundle != null
        ? originalBundle.getLong("referrer_click_timestamp_seconds")
        : clickTimestampSeconds;
  }

  public long getInstallBeginTimestampSeconds() {
    return originalBundle != null
        ? originalBundle.getLong("install_begin_timestamp_seconds")
        : installBeginTimestampSeconds;
  }

  public boolean getGooglePlayInstantParam() {
    return originalBundle != null
        ? originalBundle.getBoolean("google_play_instant")
        : googlePlayInstantParam;
  }
}
