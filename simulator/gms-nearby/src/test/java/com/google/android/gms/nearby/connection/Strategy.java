package com.google.android.gms.nearby.connection;

/** Test mirror of {@code com.google.android.gms.nearby.connection.Strategy}. */
public final class Strategy {
  public static final Strategy P2P_CLUSTER = new Strategy("P2P_CLUSTER");
  public static final Strategy P2P_STAR = new Strategy("P2P_STAR");
  public static final Strategy P2P_POINT_TO_POINT = new Strategy("P2P_POINT_TO_POINT");

  private final String name;

  private Strategy(String name) {
    this.name = name;
  }

  @Override
  public String toString() {
    return name;
  }
}
