package com.google.mlkit.vision.codescanner;

import com.google.android.gms.tasks.Task;
import com.google.mlkit.vision.barcode.common.Barcode;

/** Test-only mirror of {@code com.google.mlkit.vision.codescanner.GmsBarcodeScanner}. */
public interface GmsBarcodeScanner {
  Task<Barcode> startScan();
}
