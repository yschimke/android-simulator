package com.facebook.soloader;

/** Stands in for SoLoader in {@code SoLoaderHostTest}: only the field the host reads. */
public final class SoLoader {
  // Named as R8 might name it: the host finds it by its type's shape.
  public static ExternalSoMapping o;

  private SoLoader() {}
}
