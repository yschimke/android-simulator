package com.google.android.gms.auth.blockstore;

public class StoreBytesData {
  private final byte[] bytes;
  private final String key;
  private final boolean backupToCloud;

  public StoreBytesData(byte[] bytes, String key, boolean backupToCloud) {
    this.bytes = bytes;
    this.key = key;
    this.backupToCloud = backupToCloud;
  }

  public byte[] getBytes() {
    return bytes;
  }

  public String getKey() {
    return key;
  }

  public boolean shouldBackupToCloud() {
    return backupToCloud;
  }
}
