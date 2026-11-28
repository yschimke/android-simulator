package com.google.mlkit.vision.barcode.common.internal;

/** Test-only mirror of {@code com.google.mlkit.vision.barcode.common.internal.BarcodeSource}. */
public interface BarcodeSource {
  String getRawValue();

  String getDisplayValue();

  int getFormat();

  int getValueType();

  byte[] getRawBytes();
}
