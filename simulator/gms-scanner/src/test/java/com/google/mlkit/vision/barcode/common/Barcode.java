package com.google.mlkit.vision.barcode.common;

import com.google.mlkit.vision.barcode.common.internal.BarcodeSource;

/** Test-only mirror of {@code com.google.mlkit.vision.barcode.common.Barcode}. */
public class Barcode {
  private final BarcodeSource source;

  public Barcode(BarcodeSource source) {
    this.source = source;
  }

  public String getRawValue() {
    return source.getRawValue();
  }

  public String getDisplayValue() {
    return source.getDisplayValue();
  }

  public int getFormat() {
    return source.getFormat();
  }

  public int getValueType() {
    return source.getValueType();
  }

  public byte[] getRawBytes() {
    return source.getRawBytes();
  }
}
