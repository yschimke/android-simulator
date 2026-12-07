package org.matrix.rustsdk;

import android.content.Context;

/**
 * Element X's own {@code org.matrix.rustsdk.Android} (libraries/matrix/impl), which sdk-android
 * does not ship: it loads libmatrix_sdk_ffi with {@link System#loadLibrary} and hands the SDK the
 * app's {@link Context} before anything else touches it ({@code PlatformInitializer}). The library
 * exports its {@code init} as a JNI function.
 */
public final class Android {
  static {
    System.loadLibrary("matrix_sdk_ffi");
  }

  private Android() {}

  public static native void init(Context context);
}
