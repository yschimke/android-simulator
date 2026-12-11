package com.facebook.soloader;

/** Stands in for SoLoader in {@code SoLoaderHostTest}: only the field the host reads. */
public final class SoLoader {
  // Named as R8 might name it: the host finds it by its type's shape.
  public static ExternalSoMapping o;

  // As LNReader 2.1.5's R8 left it: typed as the mapping class itself, its interface removed.
  public static com.facebook.react.soloader.OpenSourceMergedSoMapping p;

  private SoLoader() {}
}
