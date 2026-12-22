/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim;

/**
 * apksim answers native code's opens of {@code /system/fonts}, {@code /proc} and {@code /sdcard}
 * with a library of its own (libdevicepaths), which is not ported: here they are the host's.
 */
final class DevicePaths {
  private DevicePaths() {}

  static void fonts() {}
}
