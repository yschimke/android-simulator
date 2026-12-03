package com.facebook.soloader;

/** Stands in for SoLoader in {@code ShadowSoLoaderTest}: only the field the shadow reads. */
public final class SoLoader {
  public static Object externalSoMapping;

  private SoLoader() {}
}
