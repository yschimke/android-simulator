package com.facebook.react.soloader;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * React Native's mapping as LNReader 2.1.5's R8 left it: no {@code ExternalSoMapping} interface, its
 * {@code mapLibName} inlined into SoLoader, only {@code invokeJniOnload} (renamed {@code a}) and
 * jni_lib_merge's natives. Never called: the natives only name the merged libraries.
 */
public final class OpenSourceMergedSoMapping {
  public final List<String> initialized = Collections.synchronizedList(new ArrayList<>());

  public void a(String name) {
    initialized.add(name);
  }

  public static native int libreactnative_so();

  public static native int libhermestooling_so();

  public static native int libreact_featureflagsjni_so();

  public static native int libreactnativejni_so();

  public static native int libyoga_so();

  public static native int libhermes_executor_so();

  public static native int libjsijniprofiler_so();
}
