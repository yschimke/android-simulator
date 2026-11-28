package com.google.mlkit.vision.documentscanner;

import android.app.Activity;
import android.content.IntentSender;
import com.google.android.gms.tasks.Task;

/** Test-only mirror of {@code com.google.mlkit.vision.documentscanner.GmsDocumentScanner}. */
public interface GmsDocumentScanner {
  Task<IntentSender> getStartScanIntent(Activity activity);
}
