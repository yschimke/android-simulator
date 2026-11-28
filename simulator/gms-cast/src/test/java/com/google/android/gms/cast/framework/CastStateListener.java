package com.google.android.gms.cast.framework;

/**
 * Minimal SDK mirror of {@code com.google.android.gms.cast.framework.CastStateListener} for tests.
 */
public interface CastStateListener {
  void onCastStateChanged(int newState);
}
