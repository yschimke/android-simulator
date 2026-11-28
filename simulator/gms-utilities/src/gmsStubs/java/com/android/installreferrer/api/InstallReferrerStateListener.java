package com.android.installreferrer.api;

/** Compile-only stub mirroring {@code com.android.installreferrer:installreferrer}. */
public interface InstallReferrerStateListener {
  void onInstallReferrerSetupFinished(int responseCode);

  void onInstallReferrerServiceDisconnected();
}
