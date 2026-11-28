package com.google.android.gms.threadnetwork;

import android.content.Intent;

/** Test-only mirror of {@code com.google.android.gms.threadnetwork.ThreadNetworkCredentials}. */
public final class ThreadNetworkCredentials {

  private final byte[] activeOperationalDataset;
  private final String networkName;

  public ThreadNetworkCredentials(byte[] activeOperationalDataset, String networkName) {
    this.activeOperationalDataset = activeOperationalDataset.clone();
    this.networkName = networkName;
  }

  public static ThreadNetworkCredentials fromActiveOperationalDataset(byte[] dataset) {
    return new ThreadNetworkCredentials(dataset, "ThreadNet");
  }

  public static ThreadNetworkCredentials fromIntentSenderResultData(Intent intent) {
    throw new IllegalArgumentException("Unshadowed SDK parser requires GMS result format");
  }

  public byte[] getActiveOperationalDataset() {
    return activeOperationalDataset.clone();
  }

  public String getNetworkName() {
    return networkName;
  }
}
