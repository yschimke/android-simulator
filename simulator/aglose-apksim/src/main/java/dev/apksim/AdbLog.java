/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim;

/** apksim's logcat takes native code's lines from the loader. Here they are on stderr alone. */
final class AdbLog {
  private AdbLog() {}

  static void nativeLog() {}
}
