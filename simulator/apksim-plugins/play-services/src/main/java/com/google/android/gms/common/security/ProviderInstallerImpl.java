package com.google.android.gms.common.security;

import android.content.Context;

/**
 * What {@code ProviderInstaller.installIfNeeded} loads from Play services by name, to bring an old device's TLS up to
 * date. The runtime's is current: it stays as it is.
 */
public final class ProviderInstallerImpl {
  private ProviderInstallerImpl() {}

  public static void insertProvider(Context context) {}

  public static void reportRequestStats2(Context context, long before, long after) {}
}
