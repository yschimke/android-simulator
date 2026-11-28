package com.google.android.gms.threadnetwork;

import android.content.IntentSender;

/** Test-only mirror of {@code com.google.android.gms.threadnetwork.IntentSenderResult}. */
public final class IntentSenderResult {

  private final IntentSender intentSender;

  public IntentSenderResult(IntentSender intentSender) {
    this.intentSender = intentSender;
  }

  public IntentSender getIntentSender() {
    return intentSender;
  }
}
