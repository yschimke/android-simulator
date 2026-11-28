package com.google.android.play.core.install;

/** Test-only mirror of {@code com.google.android.play.core.install.InstallState}. */
public final class InstallState {
  public final int installStatus;
  public final long bytesDownloaded;
  public final long totalBytesToDownload;
  public final int installErrorCode;
  public final String packageName;

  private InstallState(
      int installStatus,
      long bytesDownloaded,
      long totalBytesToDownload,
      int installErrorCode,
      String packageName) {
    this.installStatus = installStatus;
    this.bytesDownloaded = bytesDownloaded;
    this.totalBytesToDownload = totalBytesToDownload;
    this.installErrorCode = installErrorCode;
    this.packageName = packageName;
  }

  public static InstallState zza(
      int installStatus,
      long bytesDownloaded,
      long totalBytesToDownload,
      int installErrorCode,
      String packageName) {
    return new InstallState(
        installStatus, bytesDownloaded, totalBytesToDownload, installErrorCode, packageName);
  }

  public int installStatus() {
    return installStatus;
  }
}
