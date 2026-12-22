/*
 * Not a copy: Android Simulator's stand-in for apksim's class of this name, with only what the
 * copied classes beside it call (see this module's NOTICE).
 */
package dev.apksim;

/** apksim's loader for a test APK, of which there is never an instance here. */
final class LiveInstrumentation {
  private LiveInstrumentation() {}

  static final class Loader extends ClassLoader {
    private Loader() {}
  }
}
