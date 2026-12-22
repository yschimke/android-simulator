package com.google.firebase.auth;

/** Test-only stand-in for FirebaseAuth: where it was last pointed. */
public class FirebaseAuth {
  private static final FirebaseAuth INSTANCE = new FirebaseAuth();
  public static String wiredTo;

  public static FirebaseAuth getInstance() {
    return INSTANCE;
  }

  public void useEmulator(String host, int port) {
    wiredTo = host + ":" + port;
  }
}
