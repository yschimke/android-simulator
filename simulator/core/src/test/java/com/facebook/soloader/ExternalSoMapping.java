package com.facebook.soloader;

/** Stands in for SoLoader's mapping interface in {@code SoLoaderHostTest}. */
public interface ExternalSoMapping {
  String mapLibName(String libraryName);

  void invokeJniOnload(String libraryName);
}
