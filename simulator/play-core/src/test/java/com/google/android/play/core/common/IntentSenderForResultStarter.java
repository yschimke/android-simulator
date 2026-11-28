package com.google.android.play.core.common;

import android.content.Intent;
import android.content.IntentSender;
import android.os.Bundle;

/** Test-only mirror of {@code com.google.android.play.core.common.IntentSenderForResultStarter}. */
public interface IntentSenderForResultStarter {
  void startIntentSenderForResult(
      IntentSender intent,
      int requestCode,
      Intent fillInIntent,
      int flagsMask,
      int flagsValues,
      int extraFlags,
      Bundle options);
}
