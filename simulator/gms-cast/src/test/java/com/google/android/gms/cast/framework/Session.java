package com.google.android.gms.cast.framework;

/** Minimal SDK mirror of {@code com.google.android.gms.cast.framework.Session} for tests. */
public abstract class Session {

  protected Session() {}

  public boolean isConnected() {
    return false;
  }

  public String getSessionId() {
    return null;
  }
}
