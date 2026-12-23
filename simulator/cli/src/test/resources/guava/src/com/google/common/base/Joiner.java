package com.google.common.base;

public class Joiner implements Comparable<Joiner> {
  public static int count;
  private final String separator;

  protected Joiner(String separator, byte unused) {
    this.separator = separator;
  }

  public static Joiner on(String separator, long[] sizes) {
    return new Joiner(separator, (byte) 0);
  }

  void internal() {}

  @Override
  public int compareTo(Joiner other) {
    return separator.compareTo(other.separator);
  }

  @Override
  public String toString() {
    return separator;
  }
}
