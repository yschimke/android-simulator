package com.google.android.gms.threadnetwork;

/** Test-only mirror of {@code com.google.android.gms.threadnetwork.ThreadBorderAgent}. */
public final class ThreadBorderAgent {

  private final byte[] id;

  public ThreadBorderAgent(byte[] id) {
    this.id = id.clone();
  }

  public byte[] getId() {
    return id.clone();
  }
}
